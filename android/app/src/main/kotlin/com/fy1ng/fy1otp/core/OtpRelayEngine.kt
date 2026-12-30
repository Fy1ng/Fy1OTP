package com.fy1ng.fy1otp.core

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Bounded, idempotent wake lease abstraction so SMS delivery & retry keep the CPU awake
 * across short Doze-wake HTTP retries without coupling unit tests to Android PowerManager.
 */
fun interface WakeLease {
    fun release()
}

object WakeLockHelper {
    fun acquireBounded(context: Context, tag: String, timeoutMs: Long): WakeLease {
        val pm = runCatching {
            context.applicationContext.getSystemService(PowerManager::class.java)
        }.getOrNull() ?: return WakeLease {}
        val wl = runCatching {
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                setReferenceCounted(false)
                acquire(timeoutMs.coerceIn(1_000L, 30_000L))
            }
        }.getOrNull() ?: return WakeLease {}
        val released = AtomicBoolean(false)
        return WakeLease {
            if (released.compareAndSet(false, true)) {
                runCatching {
                    if (wl.isHeld) wl.release()
                }
            }
        }
    }
}

enum class SmsCaptureSource {
    BROADCAST,
    NOTIFICATION,
}

enum class NotificationRedactionKind {
    ANDROID_SENSITIVE,
    ROM_STAR_MASKED,
}

enum class RelayEventStatus {
    DELIVERED,
    DEDUPLICATED,
    RETRYING,
    REJECTED,
    EXPIRED,
    IGNORED_NON_OTP,
}

/**
 * Strictly RAM-only diagnostic entry. Never stores OTP codes or SMS bodies.
 */
data class RelayActivityItem(
    val id: Long,
    val timestampEpochMs: Long,
    val maskedSource: String,
    val simSlot: Int,
    val redacted: Boolean,
    val status: RelayEventStatus,
    val detail: String,
)

enum class ConnectionHealthState {
    UNPAIRED,
    IDLE_PAUSED,
    HEALTHY,
    DEGRADED_RETRYING,
    AUTH_ERROR,
    KEYSTORE_LOCKED_OR_ERROR,
}

data class RelayRuntimeState(
    val health: ConnectionHealthState = ConnectionHealthState.UNPAIRED,
    val statusSummary: String = "尚未配对服务端",
    val pendingQueueCount: Int = 0,
    val deliveredCountSession: Int = 0,
    val lastSuccessEpochMs: Long? = null,
    val fgsRestrictedNotice: String? = null,
    val notificationRedactionAlert: NotificationRedactionKind? = null,
)

interface MonotonicClock {
    fun elapsedRealtimeMs(): Long
    fun currentWallTimeMs(): Long
}

object SystemMonotonicClock : MonotonicClock {
    override fun elapsedRealtimeMs(): Long = android.os.SystemClock.elapsedRealtime()
    override fun currentWallTimeMs(): Long = System.currentTimeMillis()
}

private class PendingSmsItem(
    val activityId: Long,
    val epoch: Long,
    val origin: String,
    val messageId: String,
    val source: SmsCaptureSource,
    val sender: String,
    val maskedSource: String,
    val simSlot: Int,
    var body: String,
    var code: String,
    val issuer: String,
    val parsedTtlSec: Int?,
    var redacted: Boolean,
    val capturedWallMs: Long,
    val capturedElapsedMs: Long,
    val maxServerTtlSec: Int,
    val maxClientRetentionSec: Int,
    var attempts: Int = 0,
    var nextAttemptElapsedMs: Long = 0L,
    var inFlight: Boolean = false,
    var wakeLease: WakeLease? = null,
) {
    fun effectiveRetentionSec(): Int {
        return if (parsedTtlSec != null && parsedTtlSec >= OtpExtractor.MIN_PARSED_TTL_SECONDS) {
            minOf(parsedTtlSec, OtpRelayEngine.MAX_CLIENT_DYNAMIC_RETENTION_SECONDS)
        } else {
            minOf(maxClientRetentionSec, maxServerTtlSec)
        }
    }

    fun expiryDeadlineElapsedMs(): Long {
        return capturedElapsedMs + effectiveRetentionSec() * 1_000L
    }

    fun releaseWakeLease() {
        val lease = wakeLease
        wakeLease = null
        lease?.release()
    }

    fun wipeSecrets() {
        body = ""
        code = ""
        releaseWakeLease()
    }
}

private data class RecentCodeRecord(
    val source: SmsCaptureSource,
    val capturedElapsedMs: Long,
)

/**
 * Pure in-memory SMS OTP relay coordinator:
 * - Zero disk persistence (no WorkManager, no SQLite, no OTPs in logs or UI state bundles).
 * - Single-mutex concurrency discipline: `inFlight` prevents concurrent duplicate sends;
 *   wake timers are sleep-only jobs scheduled strictly inside `mutex.withLock` (zero self-cancellation).
 * - Application-scoped execution: `submitIncomingSms` runs on `externalScope` so `BroadcastReceiver`
 *   timeouts never orphan queued items or skip TTL cleanup.
 * - Instant atomic call cancellation + RAM wipe on stopMonitoring, server switch, or unpair.
 */
class OtpRelayEngine(
    private val credentialStore: CredentialStore,
    private val apiClient: Fy1OtpApiClient,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val isUserUnlockedProvider: () -> Boolean = { true },
    private val externalScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val retryDelaysMs: LongArray = longArrayOf(1_000L, 2_500L, 6_000L, 15_000L, 30_000L),
    private val onLocalSmsCodeCaptured: (String) -> Unit = {},
    private val maxSmsWakeLeaseMs: Long = MAX_SMS_WAKE_LEASE_MS,
) {
    private val mutex = Mutex()
    private val epochCounter = AtomicLong(1L)
    private val redactionEpochCounter = AtomicLong(0L)
    private val activityIdCounter = AtomicLong(1L)

    private val queue = ArrayDeque<PendingSmsItem>()
    private val seenFingerprints = LinkedHashMap<String, Pair<String, Long>>()
    private val recentCodes = LinkedHashMap<String, RecentCodeRecord>()
    private val seenRedactionKeys = LinkedHashMap<String, Long>()

    // Sleep-only wake timer protected strictly by `mutex`; never cancels active drain workers.
    private var nextWakeTimerJob: Job? = null

    private val _runtimeState = MutableStateFlow(RelayRuntimeState())
    val runtimeState: StateFlow<RelayRuntimeState> = _runtimeState.asStateFlow()

    private val _recentActivity = MutableStateFlow<List<RelayActivityItem>>(emptyList())
    val recentActivity: StateFlow<List<RelayActivityItem>> = _recentActivity.asStateFlow()

    init {
        refreshBaselineState()
    }

    fun refreshBaselineState() {
        val keystoreErr = credentialStore.keystoreError.value
        val cred = credentialStore.credentials.value
        val prefs = credentialStore.preferences.value
        val cur = _runtimeState.value

        val next = when {
            !isUserUnlockedProvider() || keystoreErr != null -> cur.copy(
                health = ConnectionHealthState.KEYSTORE_LOCKED_OR_ERROR,
                statusSummary = keystoreErr ?: "手机重启后尚未解锁, 解锁后自动恢复",
            )
            cred == null -> cur.copy(
                health = ConnectionHealthState.UNPAIRED,
                statusSummary = "尚未配对电脑或服务端",
                pendingQueueCount = 0,
            )
            !prefs.monitoringEnabled -> cur.copy(
                health = ConnectionHealthState.IDLE_PAUSED,
                statusSummary = "短信监听已暂停 · ${cred.origin}",
                pendingQueueCount = 0,
            )
            cur.health == ConnectionHealthState.AUTH_ERROR -> cur
            cur.health == ConnectionHealthState.DEGRADED_RETRYING && cur.pendingQueueCount > 0 -> cur
            else -> cur.copy(
                health = ConnectionHealthState.HEALTHY,
                statusSummary = "监听就绪 · ${cred.origin}",
            )
        }
        _runtimeState.value = next
    }

    fun setForegroundServiceRestrictionNotice(notice: String?) {
        _runtimeState.value = _runtimeState.value.copy(fgsRestrictedNotice = notice)
    }

    fun clearNotificationRedactionAlert() {
        _runtimeState.value = _runtimeState.value.copy(notificationRedactionAlert = null)
    }

    /**
     * Records an in-memory-only diagnostic when the system redacts an SMS notification
     * (Android 15+ sensitive redaction or OEM star-masking), throttled per notification key.
     */
    fun reportNotificationRedacted(kind: NotificationRedactionKind, notificationKey: String) {
        if (!isNotificationFallbackGateOpen()) return
        val nowElapsed = clock.elapsedRealtimeMs()
        val nowWall = clock.currentWallTimeMs()
        val throttledKey = "${kind.name}|$notificationKey"
        synchronized(seenRedactionKeys) {
            val prev = seenRedactionKeys[throttledKey]
            if (prev != null && nowElapsed - prev < REDACTION_THROTTLE_MS) {
                return
            }
            seenRedactionKeys[throttledKey] = nowElapsed
            while (seenRedactionKeys.size > 32) {
                val first = seenRedactionKeys.keys.firstOrNull() ?: break
                seenRedactionKeys.remove(first)
            }
        }
        _runtimeState.value = _runtimeState.value.copy(notificationRedactionAlert = kind)
        val detail = when (kind) {
            NotificationRedactionKind.ANDROID_SENSITIVE ->
                "系统隐藏了敏感通知正文 (Android 15+ 保护), 请在状态页按指引通过 Shizuku 或电脑 ADB 单应用放行"
            NotificationRedactionKind.ROM_STAR_MASKED ->
                "系统信息隐私保护将通知内验证码打码为星号, 请在系统「信息 -> 设置 -> 隐私保护」关闭验证码安全保护"
        }
        recordActivity(
            RelayActivityItem(
                id = activityIdCounter.getAndIncrement(),
                timestampEpochMs = nowWall,
                maskedSource = "系统信息通知",
                simSlot = 0,
                redacted = true,
                status = RelayEventStatus.REJECTED,
                detail = detail,
            )
        )
    }

    /**
     * Immediately bumps epoch, atomically blocks & cancels all pre-epoch OkHttp calls,
     * and wipes all queued SMS items in RAM.
     */
    suspend fun cancelAndPurgeQueue(newSummary: String? = null) {
        val bumpedEpoch = epochCounter.incrementAndGet()
        apiClient.cancelCallsBeforeEpoch(bumpedEpoch)
        mutex.withLock {
            nextWakeTimerJob?.cancel()
            nextWakeTimerJob = null
            for (item in queue) {
                item.wipeSecrets()
            }
            queue.clear()
            recentCodes.clear()
            _runtimeState.value = _runtimeState.value.copy(
                pendingQueueCount = 0,
                notificationRedactionAlert = null,
            )
        }
        refreshBaselineState()
        if (newSummary != null) {
            _runtimeState.value = _runtimeState.value.copy(statusSummary = newSummary)
        }
    }

    /**
     * Upgrades already-queued SMS items to redacted mode immediately when the user turns on
     * local redaction while offline/retrying, cancelling any in-flight unredacted HTTP call.
     * Turning redaction OFF never restores already-wiped plaintext bodies.
     */
    suspend fun onRedactedModeChanged(redactedEnabled: Boolean) {
        if (!redactedEnabled) return
        val newRedEpoch = redactionEpochCounter.incrementAndGet()
        // Advance gate BEFORE locking/wiping so any snapshot already built but not yet registered
        // in OkHttp is rejected atomically inside callGateLock!
        apiClient.advanceRedactionEpochAndCancelUnredacted(newRedEpoch)
        mutex.withLock {
            for (item in queue) {
                if (!item.redacted) {
                    item.body = ""
                    item.redacted = true
                }
            }
        }
    }

    fun clearActivityHistory() {
        _recentActivity.value = emptyList()
    }

    suspend fun onNetworkAvailable() {
        if (!isActiveGateOpen()) return
        drainQueueNow()
    }

    /**
     * Submits a live incoming SMS onto `externalScope` so `SmsBroadcastReceiver`'s bounded
     * `goAsync()` timeout never cancels the engine's own delivery/retry/TTL lifecycle.
     * Ownership of [wakeLease] transfers to the queued [PendingSmsItem] so the CPU stays
     * awake across short Doze-wake HTTP retries and is released immediately on terminal outcome
     * or at [maxSmsWakeLeaseMs].
     */
    fun submitIncomingSms(
        sender: String,
        body: String,
        simSlot: Int,
        source: SmsCaptureSource = SmsCaptureSource.BROADCAST,
        wakeLease: WakeLease? = null,
    ): Deferred<Unit> {
        if (source == SmsCaptureSource.NOTIFICATION) {
            if (!isNotificationFallbackGateOpen()) {
                wakeLease?.release()
                return CompletableDeferred(Unit)
            }
        } else if (!isActiveGateOpen()) {
            wakeLease?.release()
            return CompletableDeferred(Unit)
        }
        val submittedEpoch = epochCounter.get()
        val submittedOrigin = credentialStore.credentials.value?.origin
        if (submittedOrigin == null) {
            wakeLease?.release()
            return CompletableDeferred(Unit)
        }

        val firstAttemptDone = CompletableDeferred<Unit>()
        val leaseRef = AtomicReference<WakeLease?>(wakeLease)
        val job = externalScope.launch {
            try {
                processIncomingSmsInternal(
                    sender = sender,
                    body = body,
                    simSlot = simSlot,
                    source = source,
                    expectedEpoch = submittedEpoch,
                    expectedOrigin = submittedOrigin,
                    takeWakeLease = { leaseRef.getAndSet(null) },
                )
            } finally {
                leaseRef.getAndSet(null)?.release()
                firstAttemptDone.complete(Unit)
            }
        }
        job.invokeOnCompletion {
            leaseRef.getAndSet(null)?.release()
            firstAttemptDone.complete(Unit)
        }
        return firstAttemptDone
    }

    suspend fun handleIncomingSms(
        sender: String,
        body: String,
        simSlot: Int,
        source: SmsCaptureSource = SmsCaptureSource.BROADCAST,
        wakeLease: WakeLease? = null,
    ) {
        submitIncomingSms(
            sender = sender,
            body = body,
            simSlot = simSlot,
            source = source,
            wakeLease = wakeLease,
        ).await()
    }

    private suspend fun processIncomingSmsInternal(
        sender: String,
        body: String,
        simSlot: Int,
        source: SmsCaptureSource,
        expectedEpoch: Long,
        expectedOrigin: String,
        takeWakeLease: () -> WakeLease? = { null },
    ) {
        if (source == SmsCaptureSource.NOTIFICATION) {
            if (!isNotificationFallbackGateOpen()) return
        } else if (!isActiveGateOpen()) {
            return
        }
        val cred = credentialStore.credentials.value ?: return
        if (cred.origin != expectedOrigin || epochCounter.get() != expectedEpoch) return
        val prefs = credentialStore.preferences.value
        val activeEpoch = expectedEpoch

        val cleanSender = sender.trim().take(128)
        val cleanBody = body.trim()
        if (cleanBody.isEmpty() || cleanBody.length > 4096) return

        val captureWallMs = clock.currentWallTimeMs()
        val captureElapsedMs = clock.elapsedRealtimeMs()

        // 1. Strict local OTP extraction & privacy filter:
        // Non-OTP personal texts, payments, parcel pickup codes, order receipts, and promo codes never leave the phone.
        val extracted = OtpExtractor.extractSms(
            sender = cleanSender,
            body = cleanBody,
            allowSenderAsIssuer = (source == SmsCaptureSource.NOTIFICATION),
        )
        val maskedSource = OtpExtractor.maskDisplaySource(extracted.issuer, cleanSender, extracted.code)
        if (!extracted.found || !extracted.outboundEligible) {
            if (source == SmsCaptureSource.BROADCAST) {
                recordActivity(
                    RelayActivityItem(
                        id = activityIdCounter.getAndIncrement(),
                        timestampEpochMs = captureWallMs,
                        maskedSource = maskedSource,
                        simSlot = simSlot,
                        redacted = prefs.redactedMode,
                        status = RelayEventStatus.IGNORED_NON_OTP,
                        detail = "非验证码短信, 已在本地忽略 (未外发)",
                    )
                )
            }
            return
        }

        val serverTtlSec = cred.serverOtpTtlSeconds.coerceIn(60, 900)
        val clientMaxRetentionSec = minOf(serverTtlSec, MAX_CLIENT_RETENTION_SECONDS)
        val normCodeKey = extracted.code.trim().uppercase()

        // 2. Deterministic in-memory deduplication & cross-channel coordination:
        // - If BROADCAST already captured this code within 30s, drop redundant NOTIFICATION silently.
        // - If NOTIFICATION arrived first, ALLOW subsequent BROADCAST through so server enriches TTL/domainHints/SIM.
        val fingerprint = sha256Hex("${source.name}|$cleanSender|$cleanBody")
        val claimedItem: PendingSmsItem = mutex.withLock {
            val latestCred = credentialStore.credentials.value
            val gateOk = if (source == SmsCaptureSource.NOTIFICATION) {
                isNotificationFallbackGateOpen()
            } else {
                isActiveGateOpen()
            }
            if (!gateOk ||
                epochCounter.get() != activeEpoch ||
                latestCred == null ||
                latestCred.origin != expectedOrigin
            ) {
                return
            }
            evictExpiredFingerprintsLocked(captureElapsedMs)
            evictExpiredRecentCodesLocked(captureElapsedMs)
            evictExpiredQueueItemsLocked(captureElapsedMs)

            if (seenFingerprints.containsKey(fingerprint)) {
                return
            }
            val recentCode = recentCodes[normCodeKey]
            if (recentCode != null && captureElapsedMs - recentCode.capturedElapsedMs <= CROSS_CHANNEL_DEDUPE_MS) {
                if (source == SmsCaptureSource.NOTIFICATION) {
                    // Broadcast (or earlier notification) already handled this code; drop quietly.
                    return
                }
                if (recentCode.source == SmsCaptureSource.BROADCAST) {
                    // Already captured by broadcast within window.
                    return
                }
                // Otherwise: earlier was NOTIFICATION, current is fuller BROADCAST -> allow enrichment push!
            }
            recentCodes[normCodeKey] = RecentCodeRecord(source = source, capturedElapsedMs = captureElapsedMs)

            val bucket = captureWallMs / 120_000L
            val messageId = sha256Hex("$fingerprint|$bucket").take(16)
            seenFingerprints[fingerprint] = messageId to captureElapsedMs

            val currentRedacted = credentialStore.preferences.value.redactedMode
            val ownedLease = takeWakeLease()
            val pending = PendingSmsItem(
                activityId = activityIdCounter.getAndIncrement(),
                epoch = activeEpoch,
                origin = cred.origin,
                messageId = messageId,
                source = source,
                sender = cleanSender,
                maskedSource = maskedSource,
                simSlot = simSlot.coerceIn(0, 2),
                body = if (currentRedacted) "" else cleanBody,
                code = extracted.code,
                issuer = extracted.issuer.take(128),
                parsedTtlSec = extracted.ttlSeconds,
                redacted = currentRedacted,
                capturedWallMs = captureWallMs,
                capturedElapsedMs = captureElapsedMs,
                maxServerTtlSec = serverTtlSec,
                maxClientRetentionSec = clientMaxRetentionSec,
                nextAttemptElapsedMs = captureElapsedMs,
                inFlight = true,
                wakeLease = ownedLease,
            )

            while (queue.size >= MAX_QUEUE_ITEMS) {
                val dropCandidate = queue.firstOrNull { !it.inFlight } ?: queue.first()
                dropCandidate.wipeSecrets()
                queue.remove(dropCandidate)
            }
            queue.addLast(pending)
            _runtimeState.value = _runtimeState.value.copy(pendingQueueCount = queue.size)
            rescheduleWakeTimerLocked(captureElapsedMs)
            if (ownedLease != null) {
                externalScope.launch {
                    delay(maxSmsWakeLeaseMs.coerceAtLeast(100L))
                    mutex.withLock {
                        pending.releaseWakeLease()
                    }
                }
            }
            pending
        }

        runCatching { onLocalSmsCodeCaptured(claimedItem.code) }
        executeClaimedAttempt(claimedItem)
    }

    suspend fun drainQueueNow() {
        while (true) {
            val nextItem: PendingSmsItem = mutex.withLock {
                val nowElapsed = clock.elapsedRealtimeMs()
                val expired = evictExpiredQueueItemsLocked(nowElapsed)
                for (exp in expired) {
                    recordActivity(
                        RelayActivityItem(
                            id = exp.activityId,
                            timestampEpochMs = exp.capturedWallMs,
                            maskedSource = exp.maskedSource,
                            simSlot = exp.simSlot,
                            redacted = exp.redacted,
                            status = RelayEventStatus.EXPIRED,
                            detail = "内存队列等待超时已自动销毁",
                        )
                    )
                }
                if (!isActiveGateOpen()) {
                    nextWakeTimerJob?.cancel()
                    nextWakeTimerJob = null
                    return
                }
                val candidate = queue.firstOrNull { !it.inFlight && it.nextAttemptElapsedMs <= nowElapsed }
                if (candidate == null) {
                    rescheduleWakeTimerLocked(nowElapsed)
                    return
                }
                candidate.inFlight = true
                candidate
            }
            executeClaimedAttempt(nextItem)
        }
    }

    private suspend fun executeClaimedAttempt(item: PendingSmsItem) {
        val cred = credentialStore.credentials.value
        val prefs = credentialStore.preferences.value
        if (!isActiveGateOpen() || cred == null || cred.origin != item.origin || epochCounter.get() != item.epoch) {
            removeQueueItem(item)
            return
        }

        val nowElapsed = clock.elapsedRealtimeMs()
        val elapsedSinceCaptureSec = ((nowElapsed - item.capturedElapsedMs) / 1_000L).toInt().coerceAtLeast(0)
        if (elapsedSinceCaptureSec >= item.effectiveRetentionSec()) {
            removeQueueItem(item)
            recordActivity(
                RelayActivityItem(
                    id = item.activityId,
                    timestampEpochMs = item.capturedWallMs,
                    maskedSource = item.maskedSource,
                    simSlot = item.simSlot,
                    redacted = item.redacted,
                    status = RelayEventStatus.EXPIRED,
                    detail = "内存队列等待超时已自动销毁",
                )
            )
            return
        }

        // Snapshot current privacy state & redactionEpoch under lock so turning on Redacted Mode always takes effect.
        val (request, snapshotRedEpoch) = mutex.withLock {
            if (!queue.contains(item) || !isActiveGateOpen() || epochCounter.get() != item.epoch) {
                item.inFlight = false
                return
            }
            if (credentialStore.preferences.value.redactedMode && !item.redacted) {
                item.body = ""
                item.redacted = true
            }
            val currentPrefs = credentialStore.preferences.value
            val redEpoch = redactionEpochCounter.get()
            SmsIngestRequest(
                messageId = item.messageId,
                deviceId = currentPrefs.deviceId,
                deviceName = currentPrefs.deviceName,
                simSlot = item.simSlot,
                sender = item.sender,
                body = if (item.redacted) "" else item.body,
                code = item.code,
                issuer = item.issuer,
                redacted = item.redacted,
                ageSeconds = elapsedSinceCaptureSec,
                ttlSeconds = item.parsedTtlSec,
                receivedAt = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(item.capturedWallMs)),
            ) to redEpoch
        }

        val outcome = apiClient.ingestSms(
            credentials = cred,
            payload = request,
            epoch = item.epoch,
            redactionEpoch = snapshotRedEpoch,
        )

        if (!isActiveGateOpen() || epochCounter.get() != item.epoch) {
            removeQueueItem(item)
            return
        }

        when (outcome) {
            is IngestOutcome.DeliveredNew -> {
                removeQueueItem(item)
                val nowWall = clock.currentWallTimeMs()
                val cur = _runtimeState.value
                _runtimeState.value = cur.copy(
                    health = ConnectionHealthState.HEALTHY,
                    statusSummary = "实时连接正常 · ${cred.origin}",
                    deliveredCountSession = cur.deliveredCountSession + 1,
                    lastSuccessEpochMs = nowWall,
                    notificationRedactionAlert = if (item.source == SmsCaptureSource.NOTIFICATION) {
                        null
                    } else {
                        cur.notificationRedactionAlert
                    },
                )
                val channelLabel = if (item.source == SmsCaptureSource.NOTIFICATION) {
                    "已通过系统信息通知兜底送达 (${outcome.latencyMs}ms)"
                } else {
                    "已通过短信广播送达 (${outcome.latencyMs}ms)"
                }
                recordActivity(
                    RelayActivityItem(
                        id = item.activityId,
                        timestampEpochMs = item.capturedWallMs,
                        maskedSource = item.maskedSource,
                        simSlot = item.simSlot,
                        redacted = item.redacted,
                        status = RelayEventStatus.DELIVERED,
                        detail = channelLabel,
                    )
                )
            }

            is IngestOutcome.Deduplicated -> {
                removeQueueItem(item)
                val label = if (outcome.reason == "previously_deleted") {
                    "服务端已删除该条验证码 (幂等忽略)"
                } else {
                    "重复投递已由服务端去重"
                }
                recordActivity(
                    RelayActivityItem(
                        id = item.activityId,
                        timestampEpochMs = item.capturedWallMs,
                        maskedSource = item.maskedSource,
                        simSlot = item.simSlot,
                        redacted = item.redacted,
                        status = RelayEventStatus.DEDUPLICATED,
                        detail = label,
                    )
                )
            }

            is IngestOutcome.RejectedByBusiness -> {
                removeQueueItem(item)
                val (st, label) = when (outcome.reason) {
                    "expired" -> RelayEventStatus.EXPIRED to "已超出服务端有效期被拒"
                    "no_otp_detected" -> RelayEventStatus.REJECTED to "服务端未识别出有效验证码"
                    else -> RelayEventStatus.REJECTED to "服务端未接收 (${outcome.reason})"
                }
                recordActivity(
                    RelayActivityItem(
                        id = item.activityId,
                        timestampEpochMs = item.capturedWallMs,
                        maskedSource = item.maskedSource,
                        simSlot = item.simSlot,
                        redacted = item.redacted,
                        status = st,
                        detail = label,
                    )
                )
            }

            is IngestOutcome.PermanentHttpError -> {
                removeQueueItem(item)
                val nextHealth = if (outcome.httpCode == 401 || outcome.httpCode == 403) {
                    ConnectionHealthState.AUTH_ERROR
                } else {
                    _runtimeState.value.health
                }
                _runtimeState.value = _runtimeState.value.copy(
                    health = nextHealth,
                    statusSummary = outcome.message,
                )
                recordActivity(
                    RelayActivityItem(
                        id = item.activityId,
                        timestampEpochMs = item.capturedWallMs,
                        maskedSource = item.maskedSource,
                        simSlot = item.simSlot,
                        redacted = item.redacted,
                        status = RelayEventStatus.REJECTED,
                        detail = outcome.message,
                    )
                )
            }

            is IngestOutcome.CancelledByLifecycle -> {
                // If cancelled because Redacted Mode was turned ON mid-flight while epoch is still active,
                // release inFlight and immediately retry with redacted=true; otherwise purge.
                var retryImmediately = false
                mutex.withLock {
                    if (queue.contains(item) && isActiveGateOpen() && epochCounter.get() == item.epoch && item.redacted) {
                        item.inFlight = false
                        item.nextAttemptElapsedMs = clock.elapsedRealtimeMs()
                        retryImmediately = true
                    } else {
                        item.wipeSecrets()
                        queue.remove(item)
                        _runtimeState.value = _runtimeState.value.copy(pendingQueueCount = queue.size)
                        rescheduleWakeTimerLocked(clock.elapsedRealtimeMs())
                    }
                }
                if (retryImmediately) {
                    drainQueueNow()
                }
            }

            is IngestOutcome.TransientFailure -> {
                var keptForRetry = false
                var attemptNum = 0
                mutex.withLock {
                    item.inFlight = false
                    val afterElapsed = clock.elapsedRealtimeMs()
                    if (queue.contains(item) && isActiveGateOpen() && epochCounter.get() == item.epoch) {
                        val idx = item.attempts.coerceAtMost(retryDelaysMs.lastIndex)
                        val delayMs = retryDelaysMs[idx]
                        item.attempts += 1
                        attemptNum = item.attempts
                        val maxRemainingMs = item.expiryDeadlineElapsedMs() - afterElapsed
                        if (maxRemainingMs <= 300L) {
                            item.wipeSecrets()
                            queue.remove(item)
                        } else {
                            val clampedDelay = minOf(delayMs, maxRemainingMs - 100L).coerceAtLeast(200L)
                            item.nextAttemptElapsedMs = afterElapsed + clampedDelay
                            keptForRetry = true
                        }
                        _runtimeState.value = _runtimeState.value.copy(
                            health = if (queue.isNotEmpty()) ConnectionHealthState.DEGRADED_RETRYING else _runtimeState.value.health,
                            statusSummary = if (queue.isNotEmpty()) {
                                "${outcome.message} (待重试 ${queue.size} 条)"
                            } else {
                                _runtimeState.value.statusSummary
                            },
                            pendingQueueCount = queue.size,
                        )
                        rescheduleWakeTimerLocked(afterElapsed)
                    }
                }
                recordActivity(
                    RelayActivityItem(
                        id = item.activityId,
                        timestampEpochMs = item.capturedWallMs,
                        maskedSource = item.maskedSource,
                        simSlot = item.simSlot,
                        redacted = item.redacted,
                        status = if (keptForRetry) RelayEventStatus.RETRYING else RelayEventStatus.EXPIRED,
                        detail = if (keptForRetry) {
                            "${outcome.message} · 第 $attemptNum 次重试排队中"
                        } else {
                            "重试期间验证码已过期, 已从内存清除"
                        },
                    )
                )
            }
        }
    }

    /**
     * Must ONLY be called while holding `mutex`.
     * Schedules a dedicated sleep-only coroutine that wakes at the earliest retry OR expiry deadline,
     * guaranteeing queued items never linger past TTL and never cancel active drain workers.
     */
    private fun rescheduleWakeTimerLocked(nowElapsedMs: Long) {
        nextWakeTimerJob?.cancel()
        nextWakeTimerJob = null
        if (queue.isEmpty() || !isActiveGateOpen()) return

        var earliestTargetMs = Long.MAX_VALUE
        for (item in queue) {
            if (item.inFlight) continue
            val expMs = item.expiryDeadlineElapsedMs()
            if (expMs < earliestTargetMs) earliestTargetMs = expMs
            if (item.nextAttemptElapsedMs < earliestTargetMs) {
                earliestTargetMs = item.nextAttemptElapsedMs
            }
        }
        if (earliestTargetMs == Long.MAX_VALUE) return
        val waitMs = (earliestTargetMs - nowElapsedMs).coerceAtLeast(50L)

        nextWakeTimerJob = externalScope.launch {
            delay(waitMs)
            // Spawn independent drain coroutine so a subsequent rescheduleWakeTimerLocked()
            // cancelling nextWakeTimerJob never cancels the running drainQueueNow() worker!
            externalScope.launch {
                drainQueueNow()
            }
        }
    }

    private suspend fun removeQueueItem(item: PendingSmsItem) {
        mutex.withLock {
            item.inFlight = false
            item.wipeSecrets()
            queue.remove(item)
            _runtimeState.value = _runtimeState.value.copy(pendingQueueCount = queue.size)
            rescheduleWakeTimerLocked(clock.elapsedRealtimeMs())
        }
    }

    private fun evictExpiredQueueItemsLocked(nowElapsedMs: Long): List<PendingSmsItem> {
        val expired = mutableListOf<PendingSmsItem>()
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val it = iterator.next()
            if (!it.inFlight && nowElapsedMs >= it.expiryDeadlineElapsedMs()) {
                it.wipeSecrets()
                iterator.remove()
                expired.add(it)
            }
        }
        _runtimeState.value = _runtimeState.value.copy(pendingQueueCount = queue.size)
        return expired
    }

    private fun evictExpiredFingerprintsLocked(nowElapsedMs: Long) {
        val iter = seenFingerprints.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowElapsedMs - entry.value.second >= FINGERPRINT_TTL_MS) {
                iter.remove()
            }
        }
        while (seenFingerprints.size > 128) {
            val firstKey = seenFingerprints.keys.firstOrNull() ?: break
            seenFingerprints.remove(firstKey)
        }
    }

    private fun evictExpiredRecentCodesLocked(nowElapsedMs: Long) {
        val iter = recentCodes.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowElapsedMs - entry.value.capturedElapsedMs > CROSS_CHANNEL_DEDUPE_MS) {
                iter.remove()
            }
        }
        while (recentCodes.size > 64) {
            val firstKey = recentCodes.keys.firstOrNull() ?: break
            recentCodes.remove(firstKey)
        }
    }

    private fun recordActivity(item: RelayActivityItem) {
        val current = _recentActivity.value.toMutableList()
        val existingIdx = current.indexOfFirst { it.id == item.id }
        if (existingIdx >= 0) {
            current[existingIdx] = item
        } else {
            current.add(0, item)
        }
        if (current.size > MAX_ACTIVITY_ITEMS) {
            _recentActivity.value = current.take(MAX_ACTIVITY_ITEMS)
        } else {
            _recentActivity.value = current
        }
    }

    fun isActiveGateOpen(): Boolean {
        if (!isUserUnlockedProvider()) return false
        if (credentialStore.keystoreError.value != null) return false
        if (!credentialStore.preferences.value.monitoringEnabled) return false
        return credentialStore.credentials.value != null
    }

    fun isNotificationFallbackGateOpen(): Boolean {
        if (!isActiveGateOpen()) return false
        return credentialStore.preferences.value.notificationFallbackEnabled
    }

    companion object {
        const val MAX_QUEUE_ITEMS = 16
        const val MAX_ACTIVITY_ITEMS = 20
        const val MAX_CLIENT_RETENTION_SECONDS = 300
        const val MAX_CLIENT_DYNAMIC_RETENTION_SECONDS = 3600
        const val MAX_SMS_WAKE_LEASE_MS = 14_500L
        private const val FINGERPRINT_TTL_MS = 10 * 60 * 1_000L
        private const val CROSS_CHANNEL_DEDUPE_MS = 30_000L
        private const val REDACTION_THROTTLE_MS = 15_000L

        fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray())
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(((b.toInt() shr 4) and 0xF).toString(16))
                sb.append((b.toInt() and 0xF).toString(16))
            }
            return sb.toString()
        }
    }
}
