package com.fy1ng.fy1otp.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Listener callbacks wired by `AppContainer` (e.g. to `OtpAlertDispatcher`).
 * Invoked strictly outside `IncomingOtpHub`'s internal lock.
 */
interface IncomingOtpAlertListener {
    fun onAlertCandidate(otp: IncomingOtp) {}
    fun onDismissOtpAlert(otpId: String) {}
    fun onOtpRemoved(otpId: String) {}
}

private data class SemanticKey(
    val channel: String,
    val normalizedCode: String,
    val normalizedEntity: String,
)

private data class SemanticRecord(
    val otpId: String,
    val expiresAtElapsedMs: Long,
)

/**
 * Thread-safe, strictly RAM-only hub unifying incoming OTPs from both Server WebSocket reverse push
 * and local direct IMAP workers.
 *
 * Guarantees:
 * - Zero disk persistence (never touches SharedPreferences, files, or logs with OTP content).
 * - Monotonic 1s reaper removes expired OTPs lazily (zero idle wakeups when empty) and notifies listeners.
 * - `seenAlertIds`, `dismissedAlertIds`, and `usedOrDismissedIds` prevent re-alerting copied, swiped,
 *   or already-shown OTPs across reconnect snapshots and server enrichment updates.
 * - 180s cross-source semantic dedupe prevents double alerts during WS <-> Local IMAP failover.
 * - 45s local SMS self-echo suppression + `sourceDeviceId == currentDeviceId` check suppresses
 *   re-alerting non-simulated SMS relayed by this same device.
 */
class IncomingOtpHub(
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val enableBackgroundReaper: Boolean = true,
    private val reaperIntervalMs: Long = REAPER_INTERVAL_MS,
) {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<IncomingOtpAlertListener>()

    private val activeById = LinkedHashMap<String, IncomingOtp>()
    private val seenAlertIds = LinkedHashMap<String, Long>()
    private val dismissedAlertIds = LinkedHashMap<String, Long>()
    private val usedOrDismissedIds = LinkedHashMap<String, Long>()
    private val semanticDedupe = LinkedHashMap<SemanticKey, SemanticRecord>()
    private val localSmsSent = LinkedHashMap<String, Long>()

    private var reaperJob: Job? = null

    private val _activeOtps = MutableStateFlow<List<IncomingOtp>>(emptyList())
    val activeOtps: StateFlow<List<IncomingOtp>> = _activeOtps.asStateFlow()

    fun addListener(listener: IncomingOtpAlertListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: IncomingOtpAlertListener) {
        listeners.remove(listener)
    }

    fun recordLocalSmsSent(
        normalizedCode: String,
        elapsedMs: Long = clock.elapsedRealtimeMs(),
    ) {
        val norm = normalizeCode(normalizedCode)
        if (norm.isEmpty()) return
        synchronized(lock) {
            pruneMetadataLocked(elapsedMs)
            localSmsSent[norm] = elapsedMs + LOCAL_SMS_SELF_ECHO_TTL_MS
        }
    }

    fun getActive(otpId: String): IncomingOtp? {
        if (otpId.isBlank()) return null
        val nowElapsed = clock.elapsedRealtimeMs()
        val expiredIds = mutableListOf<String>()
        val found = synchronized(lock) {
            reapExpiredLocked(nowElapsed, expiredIds)
            if (expiredIds.isNotEmpty()) {
                publishActiveLocked()
                syncReaperLocked()
            }
            activeById[otpId]
        }
        dispatchRemovals(expiredIds)
        return found
    }

    fun applyServerSnapshot(
        items: List<IncomingOtp>,
        isFirstSnapshot: Boolean,
        currentDeviceId: String,
    ) {
        val nowElapsed = clock.elapsedRealtimeMs()
        val nowWall = clock.currentWallTimeMs()
        val alertsToFire = mutableListOf<IncomingOtp>()
        val dismissalsToFire = mutableListOf<String>()
        val removalsToFire = mutableListOf<String>()

        synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            reapExpiredLocked(nowElapsed, removalsToFire)
            dismissalsToFire.addAll(removalsToFire)

            val incomingServerIds = HashSet<String>(items.size)
            val eligibleIncoming = ArrayList<IncomingOtp>(items.size)
            for (item in items) {
                if (item.id.isBlank() || item.code.isBlank()) continue
                if (item.expiresAtElapsedMs <= nowElapsed) continue
                if (usedOrDismissedIds.containsKey(item.id)) continue
                if (isSmsSelfEchoLocked(item, currentDeviceId, nowElapsed)) continue
                incomingServerIds.add(item.id)
                eligibleIncoming.add(item)
            }

            // Reconcile existing SERVER_WS items: remove vanished/used ones and notify dismissal.
            val vanishedIds = activeById.values
                .filter { it.source == IncomingOtpSource.SERVER_WS && it.id !in incomingServerIds }
                .map { it.id }
            for (id in vanishedIds) {
                activeById.remove(id)
                usedOrDismissedIds[id] = nowElapsed + ID_CACHE_TTL_MS
                dismissalsToFire.add(id)
                removalsToFire.add(id)
            }

            for (item in eligibleIncoming) {
                val alreadyActive = activeById.containsKey(item.id)
                if (!alreadyActive && isCrossSourceSemanticDupeLocked(item, nowElapsed)) {
                    // Already received via another source (e.g. Local IMAP) within 180s.
                    seenAlertIds[item.id] = nowElapsed + ID_CACHE_TTL_MS
                    continue
                }

                recordSemanticLocked(item, nowElapsed)
                activeById[item.id] = item

                val alreadySeenOrDismissed = seenAlertIds.containsKey(item.id) ||
                    dismissedAlertIds.containsKey(item.id)
                if (!alreadySeenOrDismissed) {
                    seenAlertIds[item.id] = nowElapsed + ID_CACHE_TTL_MS
                    val shouldAlert = if (isFirstSnapshot) {
                        item.receivedAtWallMs > 0L &&
                            (nowWall - item.receivedAtWallMs) <= FIRST_SNAPSHOT_FRESH_ALERT_MS
                    } else {
                        true
                    }
                    if (shouldAlert) {
                        alertsToFire.add(item)
                    }
                }
            }

            publishActiveLocked()
            syncReaperLocked()
        }

        dispatchEvents(alertsToFire, dismissalsToFire, removalsToFire)
    }

    fun onServerOtpNew(
        item: IncomingOtp,
        currentDeviceId: String,
    ) {
        if (item.id.isBlank() || item.code.isBlank()) return
        val nowElapsed = clock.elapsedRealtimeMs()
        val alertsToFire = mutableListOf<IncomingOtp>()
        val expiredIds = mutableListOf<String>()

        synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            reapExpiredLocked(nowElapsed, expiredIds)

            var stateChanged = expiredIds.isNotEmpty()
            if (item.expiresAtElapsedMs > nowElapsed &&
                !usedOrDismissedIds.containsKey(item.id) &&
                !isSmsSelfEchoLocked(item, currentDeviceId, nowElapsed)
            ) {
                val existing = activeById[item.id]
                if (existing == null && isCrossSourceSemanticDupeLocked(item, nowElapsed)) {
                    // Cross-source semantic duplicate within 180s -> ignore cleanly.
                    seenAlertIds[item.id] = nowElapsed + ID_CACHE_TTL_MS
                } else {
                    recordSemanticLocked(item, nowElapsed)
                    activeById[item.id] = item
                    val alreadyAlertedOrDismissed = seenAlertIds.containsKey(item.id) ||
                        dismissedAlertIds.containsKey(item.id)
                    if (!alreadyAlertedOrDismissed) {
                        seenAlertIds[item.id] = nowElapsed + ID_CACHE_TTL_MS
                        alertsToFire.add(item)
                    }
                    stateChanged = true
                }
            }
            if (stateChanged) {
                publishActiveLocked()
                syncReaperLocked()
            }
        }

        dispatchEvents(alertsToFire, expiredIds, expiredIds)
    }

    fun onServerOtpRemoved(otpId: String) {
        if (otpId.isBlank()) return
        val nowElapsed = clock.elapsedRealtimeMs()
        var removedExisting = false
        synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            removedExisting = activeById.remove(otpId) != null
            usedOrDismissedIds[otpId] = nowElapsed + ID_CACHE_TTL_MS
            seenAlertIds[otpId] = nowElapsed + ID_CACHE_TTL_MS
            publishActiveLocked()
            syncReaperLocked()
        }
        val dismissals = listOf(otpId)
        val removals = if (removedExisting) listOf(otpId) else emptyList()
        dispatchEvents(emptyList(), dismissals, removals)
    }

    fun onServerCleared() {
        val nowElapsed = clock.elapsedRealtimeMs()
        val removedIds = mutableListOf<String>()
        synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            val iter = activeById.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.source == IncomingOtpSource.SERVER_WS) {
                    removedIds.add(entry.key)
                    usedOrDismissedIds[entry.key] = nowElapsed + ID_CACHE_TTL_MS
                    seenAlertIds[entry.key] = nowElapsed + ID_CACHE_TTL_MS
                    iter.remove()
                }
            }
            publishActiveLocked()
            syncReaperLocked()
        }
        dispatchEvents(emptyList(), removedIds, removedIds)
    }

    /**
     * Clears server-sourced active OTPs when reverse push is turned off or the server is unpaired,
     * preserving any independent Local IMAP OTPs.
     */
    fun clearServerOtps() {
        val nowElapsed = clock.elapsedRealtimeMs()
        val removedIds = mutableListOf<String>()
        synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            val iter = activeById.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.source == IncomingOtpSource.SERVER_WS) {
                    removedIds.add(entry.key)
                    iter.remove()
                }
            }
            publishActiveLocked()
            syncReaperLocked()
        }
        dispatchEvents(emptyList(), removedIds, removedIds)
    }

    fun onLocalImapOtp(item: IncomingOtp) {
        if (item.id.isBlank() || item.code.isBlank()) return
        val nowElapsed = clock.elapsedRealtimeMs()
        val alertsToFire = mutableListOf<IncomingOtp>()
        val expiredIds = mutableListOf<String>()

        synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            reapExpiredLocked(nowElapsed, expiredIds)

            var stateChanged = expiredIds.isNotEmpty()
            if (item.expiresAtElapsedMs > nowElapsed && !usedOrDismissedIds.containsKey(item.id)) {
                if (activeById[item.id] == null && isCrossSourceSemanticDupeLocked(item, nowElapsed)) {
                    // Already pushed via Server WS (or another account) within 180s -> suppress duplicate alert!
                    seenAlertIds[item.id] = nowElapsed + ID_CACHE_TTL_MS
                } else {
                    recordSemanticLocked(item, nowElapsed)
                    activeById[item.id] = item
                    val alreadyAlertedOrDismissed = seenAlertIds.containsKey(item.id) ||
                        dismissedAlertIds.containsKey(item.id)
                    if (!alreadyAlertedOrDismissed) {
                        seenAlertIds[item.id] = nowElapsed + ID_CACHE_TTL_MS
                        alertsToFire.add(item)
                    }
                    stateChanged = true
                }
            }
            if (stateChanged) {
                publishActiveLocked()
                syncReaperLocked()
            }
        }

        dispatchEvents(alertsToFire, expiredIds, expiredIds)
    }

    /**
     * Dismisses alert surfaces locally (e.g. swipe notification or tap capsule close)
     * without marking the OTP as used/read on server or IMAP.
     */
    fun dismissLocally(otpId: String) {
        if (otpId.isBlank()) return
        val nowElapsed = clock.elapsedRealtimeMs()
        synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            dismissedAlertIds[otpId] = nowElapsed + ID_CACHE_TTL_MS
            seenAlertIds[otpId] = nowElapsed + ID_CACHE_TTL_MS
        }
        dispatchEvents(emptyList(), listOf(otpId), emptyList())
    }

    /**
     * Marks an OTP as used locally immediately, removes it from active RAM state,
     * dismisses alert surfaces, and asynchronously dispatches server or local IMAP mark-read.
     */
    fun markUsedAndDismiss(
        otpId: String,
        syncRemote: Boolean,
        onServerMarkUsed: suspend (String) -> Unit = {},
        onLocalImapMarkRead: (LocalImapMailRef) -> Unit = {},
    ) {
        if (otpId.isBlank()) return
        val nowElapsed = clock.elapsedRealtimeMs()
        val removed: IncomingOtp? = synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            val existing = activeById.remove(otpId)
            usedOrDismissedIds[otpId] = nowElapsed + ID_CACHE_TTL_MS
            seenAlertIds[otpId] = nowElapsed + ID_CACHE_TTL_MS
            if (existing != null) {
                recordSemanticLocked(existing, nowElapsed)
            }
            publishActiveLocked()
            syncReaperLocked()
            existing
        }

        val removals = if (removed != null) listOf(otpId) else emptyList()
        dispatchEvents(emptyList(), listOf(otpId), removals)

        if (!syncRemote) return

        when {
            removed == null || removed.source == IncomingOtpSource.SERVER_WS -> {
                scope.launch {
                    runCatching { onServerMarkUsed(otpId) }
                }
            }
            removed.source == IncomingOtpSource.LOCAL_IMAP -> {
                val ref = removed.localImapRef
                if (ref != null) {
                    scope.launch {
                        runCatching { onLocalImapMarkRead(ref) }
                    }
                }
            }
        }
    }

    fun clearAll() {
        val removedIds: List<String> = synchronized(lock) {
            val ids = activeById.keys.toList()
            activeById.clear()
            seenAlertIds.clear()
            dismissedAlertIds.clear()
            usedOrDismissedIds.clear()
            semanticDedupe.clear()
            localSmsSent.clear()
            reaperJob?.cancel()
            reaperJob = null
            _activeOtps.value = emptyList()
            ids
        }
        dispatchEvents(emptyList(), removedIds, removedIds)
    }

    /**
     * Deterministically reaps expired active OTPs using `clock.elapsedRealtimeMs()`.
     */
    fun reapExpiredNow(): List<String> {
        val nowElapsed = clock.elapsedRealtimeMs()
        val expiredIds = mutableListOf<String>()
        synchronized(lock) {
            pruneMetadataLocked(nowElapsed)
            reapExpiredLocked(nowElapsed, expiredIds)
            if (expiredIds.isNotEmpty()) {
                publishActiveLocked()
                syncReaperLocked()
            }
        }
        dispatchRemovals(expiredIds)
        return expiredIds
    }

    fun close() {
        synchronized(lock) {
            reaperJob?.cancel()
            reaperJob = null
        }
    }

    private fun reapExpiredLocked(nowElapsed: Long, expiredOut: MutableList<String>) {
        val iter = activeById.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowElapsed >= entry.value.expiresAtElapsedMs) {
                expiredOut.add(entry.key)
                iter.remove()
            }
        }
    }

    private fun syncReaperLocked() {
        if (!enableBackgroundReaper) return
        if (activeById.isEmpty()) {
            reaperJob?.cancel()
            reaperJob = null
            return
        }
        if (reaperJob?.isActive == true) return
        reaperJob = scope.launch {
            while (isActive) {
                delay(reaperIntervalMs)
                val stillHasItems = synchronized(lock) { activeById.isNotEmpty() }
                if (!stillHasItems) {
                    synchronized(lock) {
                        if (activeById.isEmpty()) {
                            reaperJob = null
                            return@launch
                        }
                    }
                }
                reapExpiredNow()
            }
        }
    }

    private fun publishActiveLocked() {
        val sorted = activeById.values.sortedWith(
            compareByDescending<IncomingOtp> { it.receivedAtWallMs }
                .thenByDescending { it.expiresAtElapsedMs }
        )
        _activeOtps.value = sorted
    }

    private fun isSmsSelfEchoLocked(
        item: IncomingOtp,
        currentDeviceId: String,
        nowElapsed: Long,
    ): Boolean {
        if (!item.channel.equals("sms", ignoreCase = true) || item.simulated) {
            return false
        }
        val cleanCurDev = currentDeviceId.trim()
        val cleanSrcDev = item.sourceDeviceId.trim()
        if (cleanCurDev.isNotEmpty() && cleanSrcDev.isNotEmpty() && cleanCurDev == cleanSrcDev) {
            return true
        }
        val normCode = normalizeCode(item.code)
        val exp = localSmsSent[normCode]
        return exp != null && nowElapsed < exp
    }

    private fun semanticKeysFor(item: IncomingOtp): List<SemanticKey> {
        val ch = item.channel.trim().lowercase().ifEmpty { "unknown" }
        val code = normalizeCode(item.code)
        if (code.isEmpty()) return emptyList()

        val keys = ArrayList<SemanticKey>(2)
        val normIssuer = normalizeEntity(item.issuer)
        val normSender = normalizeBareSender(item.sender)
        val primaryEntity = normIssuer.ifEmpty { normSender }
        keys.add(SemanticKey(channel = ch, normalizedCode = code, normalizedEntity = primaryEntity))
        if (normIssuer.isNotEmpty() && normSender.isNotEmpty() && normSender != normIssuer) {
            keys.add(SemanticKey(channel = ch, normalizedCode = code, normalizedEntity = normSender))
        }
        return keys
    }

    private fun isCrossSourceSemanticDupeLocked(item: IncomingOtp, nowElapsed: Long): Boolean {
        for (key in semanticKeysFor(item)) {
            val rec = semanticDedupe[key]
            if (rec != null && nowElapsed < rec.expiresAtElapsedMs && rec.otpId != item.id) {
                return true
            }
        }
        return false
    }

    private fun recordSemanticLocked(item: IncomingOtp, nowElapsed: Long) {
        val exp = nowElapsed + CROSS_SOURCE_SEMANTIC_DEDUPE_TTL_MS
        for (key in semanticKeysFor(item)) {
            val prev = semanticDedupe[key]
            if (prev == null || nowElapsed >= prev.expiresAtElapsedMs) {
                semanticDedupe[key] = SemanticRecord(otpId = item.id, expiresAtElapsedMs = exp)
            } else if (prev.otpId == item.id) {
                semanticDedupe[key] = SemanticRecord(otpId = item.id, expiresAtElapsedMs = exp)
            }
        }
    }

    private fun pruneMetadataLocked(nowElapsed: Long) {
        pruneLongMap(seenAlertIds, nowElapsed, MAX_ID_CACHE_SIZE)
        pruneLongMap(dismissedAlertIds, nowElapsed, MAX_ID_CACHE_SIZE)
        pruneLongMap(usedOrDismissedIds, nowElapsed, MAX_ID_CACHE_SIZE)
        pruneLongMap(localSmsSent, nowElapsed, MAX_SMS_ECHO_CACHE_SIZE)

        val semIter = semanticDedupe.entries.iterator()
        while (semIter.hasNext()) {
            if (nowElapsed >= semIter.next().value.expiresAtElapsedMs) {
                semIter.remove()
            }
        }
        while (semanticDedupe.size > MAX_SEMANTIC_CACHE_SIZE) {
            val firstKey = semanticDedupe.keys.firstOrNull() ?: break
            semanticDedupe.remove(firstKey)
        }
    }

    private fun pruneLongMap(map: LinkedHashMap<String, Long>, nowElapsed: Long, maxSize: Int) {
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            if (nowElapsed >= iter.next().value) {
                iter.remove()
            }
        }
        while (map.size > maxSize) {
            val firstKey = map.keys.firstOrNull() ?: break
            map.remove(firstKey)
        }
    }

    private fun dispatchRemovals(removedIds: List<String>) {
        if (removedIds.isEmpty()) return
        dispatchEvents(emptyList(), removedIds, removedIds)
    }

    private fun dispatchEvents(
        alerts: List<IncomingOtp>,
        dismissals: List<String>,
        removals: List<String>,
    ) {
        if (alerts.isEmpty() && dismissals.isEmpty() && removals.isEmpty()) return
        val seenDismiss = HashSet<String>(dismissals.size)
        for (id in dismissals) {
            if (seenDismiss.add(id)) {
                for (listener in listeners) {
                    runCatching { listener.onDismissOtpAlert(id) }
                }
            }
        }
        val seenRemoved = HashSet<String>(removals.size)
        for (id in removals) {
            if (seenRemoved.add(id)) {
                for (listener in listeners) {
                    runCatching { listener.onOtpRemoved(id) }
                }
            }
        }
        for (otp in alerts) {
            for (listener in listeners) {
                runCatching { listener.onAlertCandidate(otp) }
            }
        }
    }

    companion object {
        const val REAPER_INTERVAL_MS = 1_000L
        const val FIRST_SNAPSHOT_FRESH_ALERT_MS = 20_000L
        const val CROSS_SOURCE_SEMANTIC_DEDUPE_TTL_MS = 180_000L
        const val LOCAL_SMS_SELF_ECHO_TTL_MS = 45_000L
        const val ID_CACHE_TTL_MS = 20 * 60_000L

        private const val MAX_ID_CACHE_SIZE = 512
        private const val MAX_SEMANTIC_CACHE_SIZE = 256
        private const val MAX_SMS_ECHO_CACHE_SIZE = 128

        fun normalizeCode(code: String): String =
            code.trim().uppercase().replace(Regex("[\\s-]+"), "")

        private fun normalizeEntity(raw: String): String =
            raw.trim().lowercase().replace(Regex("\\s+"), "")

        private fun normalizeBareSender(sender: String): String {
            val clean = sender.trim().lowercase()
            val start = clean.indexOf('<')
            val end = clean.indexOf('>', startIndex = (start + 1).coerceAtLeast(0))
            val bare = if (start >= 0 && end > start) {
                clean.substring(start + 1, end).trim()
            } else {
                clean
            }
            return bare.replace(Regex("\\s+"), "")
        }
    }
}
