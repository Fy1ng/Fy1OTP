package com.fy1ng.fy1otp.imap

import com.fy1ng.fy1otp.core.LocalImapCoexistenceMode
import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.ServerSyncConnectionState
import com.fy1ng.fy1otp.core.SystemMonotonicClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class CoexistenceDecision {
    RUNNING_STANDALONE,
    RUNNING_ALWAYS_LOCAL,
    RUNNING_FAILOVER,
    PAUSED_BY_SERVER,
    DISABLED_SERVER_ONLY,
}

data class CoexistenceStatus(
    val mode: LocalImapCoexistenceMode = LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED,
    val decision: CoexistenceDecision = CoexistenceDecision.PAUSED_BY_SERVER,
    val localImapActive: Boolean = false,
    val failoverActive: Boolean = false,
    val summary: String = "",
)

/**
 * Anti-conflict coexistence coordinator between server reverse-push WebSocket and local direct IMAP (B1):
 * - `SERVER_ONLY`: local IMAP is always paused (`PAUSED_BY_SERVER` / `DISABLED`).
 * - `ALWAYS_LOCAL`: enabled local IMAP accounts run continuously regardless of server WS state.
 * - `AUTO_PAUSE_WHEN_SERVER_CONNECTED` (default):
 *   - No paired server -> runs local IMAP immediately (standalone mode).
 *   - Paired server `CONNECTED` -> pauses local IMAP after a 10s stabilization window (preventing flap storms).
 *   - Paired server disconnected / `AUTH_ERROR` -> NEVER fails over immediately on Doze hiccups!
 *     Waits until `elapsedRealtime` disconnected >= 35s AND a fresh `/api/v1/health` probe returns `false`.
 * - `onNetworkTopologyChanged()` resets stale TCP sockets across active local IMAP workers immediately.
 */
class LocalImapCoexistenceController(
    private val localImapManager: LocalImapManager,
    private val coexistenceModeFlow: StateFlow<LocalImapCoexistenceMode>,
    private val hasPairedServerFlow: StateFlow<Boolean>,
    private val serverConnectionStateFlow: StateFlow<ServerSyncConnectionState>,
    private val serverDisconnectedSinceElapsedMsFlow: StateFlow<Long?>,
    private val probeServerReachable: suspend () -> Boolean,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val serverConnectedStabilizeMs: Long = DEFAULT_SERVER_STABILIZE_MS,
    private val failoverDisconnectThresholdMs: Long = DEFAULT_FAILOVER_DISCONNECT_THRESHOLD_MS,
    private val failoverReprobeIntervalMs: Long = DEFAULT_FAILOVER_REPROBE_INTERVAL_MS,
    private val hasEnabledLocalImapFlow: StateFlow<Boolean>? = null,
    autoStart: Boolean = true,
) {
    private val evalMutex = Mutex()
    private var scheduledTimerJob: Job? = null
    private var observerJob: Job? = null

    @Volatile
    private var connectedSinceElapsedMs: Long? = null
    @Volatile
    private var fallbackDisconnectedSinceElapsedMs: Long? = null
    @Volatile
    private var lastAppliedActive: Boolean? = null

    private val _status = MutableStateFlow(CoexistenceStatus())
    val status: StateFlow<CoexistenceStatus> = _status.asStateFlow()

    init {
        if (autoStart) {
            start()
        }
    }

    fun start() {
        if (observerJob != null) return
        observerJob = scope.launch {
            val enabledFlow: Flow<Boolean> = hasEnabledLocalImapFlow ?: flowOf(true)
            combine(
                coexistenceModeFlow,
                hasPairedServerFlow,
                serverConnectionStateFlow,
                serverDisconnectedSinceElapsedMsFlow,
                enabledFlow,
            ) { _, _, _, _, _ -> Unit }.collect {
                evaluateNow()
            }
        }
    }

    fun stop() {
        observerJob?.cancel()
        observerJob = null
        scheduledTimerJob?.cancel()
        scheduledTimerJob = null
        connectedSinceElapsedMs = null
        fallbackDisconnectedSinceElapsedMs = null
        lastAppliedActive = null
    }

    /**
     * Immediately resets stale TCP sockets across active local IMAP workers when switching Wi-Fi <-> 5G,
     * and re-evaluates coexistence rules.
     */
    fun onNetworkTopologyChanged() {
        localImapManager.onNetworkTopologyChanged()
        scope.launch { evaluateNow() }
    }

    /**
     * Evaluates current coexistence inputs immediately using monotonic [clock] and applies the decision.
     * Safe to invoke from production observers or deterministic JVM unit tests.
     */
    suspend fun evaluateNow(): CoexistenceStatus {
        evalMutex.withLock {
            cancelScheduledTimerLocked()

            val mode = coexistenceModeFlow.value
            val hasPairedServer = hasPairedServerFlow.value
            val serverState = serverConnectionStateFlow.value
            val nowElapsed = clock.elapsedRealtimeMs()

            if (hasEnabledLocalImapFlow?.value == false) {
                connectedSinceElapsedMs = null
                fallbackDisconnectedSinceElapsedMs = null
                return applyDecisionLocked(
                    CoexistenceStatus(
                        mode = mode,
                        decision = CoexistenceDecision.PAUSED_BY_SERVER,
                        localImapActive = false,
                        failoverActive = false,
                        summary = "未启用任何本机直连邮箱",
                    )
                )
            }

            when (mode) {
                LocalImapCoexistenceMode.SERVER_ONLY -> {
                    connectedSinceElapsedMs = null
                    fallbackDisconnectedSinceElapsedMs = null
                    return applyDecisionLocked(
                        CoexistenceStatus(
                            mode = mode,
                            decision = CoexistenceDecision.DISABLED_SERVER_ONLY,
                            localImapActive = false,
                            failoverActive = false,
                            summary = "仅使用服务端推送，本机直连邮箱已暂停",
                        )
                    )
                }

                LocalImapCoexistenceMode.ALWAYS_LOCAL -> {
                    connectedSinceElapsedMs = null
                    fallbackDisconnectedSinceElapsedMs = null
                    return applyDecisionLocked(
                        CoexistenceStatus(
                            mode = mode,
                            decision = CoexistenceDecision.RUNNING_ALWAYS_LOCAL,
                            localImapActive = true,
                            failoverActive = false,
                            summary = "始终开启本机直连邮箱",
                        )
                    )
                }

                LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED -> {
                    if (!hasPairedServer) {
                        connectedSinceElapsedMs = null
                        fallbackDisconnectedSinceElapsedMs = null
                        return applyDecisionLocked(
                            CoexistenceStatus(
                                mode = mode,
                                decision = CoexistenceDecision.RUNNING_STANDALONE,
                                localImapActive = true,
                                failoverActive = false,
                                summary = "未配对服务端，本机直连邮箱独立运行中",
                            )
                        )
                    }

                    if (serverState == ServerSyncConnectionState.CONNECTED) {
                        fallbackDisconnectedSinceElapsedMs = null
                        val currentlyRunning = lastAppliedActive == true
                        if (!currentlyRunning) {
                            connectedSinceElapsedMs = connectedSinceElapsedMs ?: nowElapsed
                            return applyDecisionLocked(
                                CoexistenceStatus(
                                    mode = mode,
                                    decision = CoexistenceDecision.PAUSED_BY_SERVER,
                                    localImapActive = false,
                                    failoverActive = false,
                                    summary = "服务端实时连接正常，本机直连邮箱已自动暂停防冲突",
                                )
                            )
                        }

                        // Currently running (e.g. recovering from failover): enforce 10s stabilization window
                        // before pausing local IMAP so flaky reconnect flaps never cause connection storms.
                        val since = connectedSinceElapsedMs ?: nowElapsed.also { connectedSinceElapsedMs = it }
                        val stableForMs = (nowElapsed - since).coerceAtLeast(0L)
                        if (stableForMs >= serverConnectedStabilizeMs) {
                            return applyDecisionLocked(
                                CoexistenceStatus(
                                    mode = mode,
                                    decision = CoexistenceDecision.PAUSED_BY_SERVER,
                                    localImapActive = false,
                                    failoverActive = false,
                                    summary = "服务端连接已稳定，本机直连邮箱已自动暂停",
                                )
                            )
                        }

                        val remainingMs = (serverConnectedStabilizeMs - stableForMs).coerceAtLeast(50L)
                        scheduleReevalLocked(remainingMs)
                        return applyDecisionLocked(
                            CoexistenceStatus(
                                mode = mode,
                                decision = CoexistenceDecision.RUNNING_FAILOVER,
                                localImapActive = true,
                                failoverActive = true,
                                summary = "服务端已重连，等待连接稳定后切回服务端推送",
                            )
                        )
                    }

                    // Server is DISCONNECTED, CONNECTING, or AUTH_ERROR.
                    connectedSinceElapsedMs = null
                    val alreadyInFailover = _status.value.decision == CoexistenceDecision.RUNNING_FAILOVER &&
                        lastAppliedActive == true
                    if (alreadyInFailover) {
                        return applyDecisionLocked(
                            CoexistenceStatus(
                                mode = mode,
                                decision = CoexistenceDecision.RUNNING_FAILOVER,
                                localImapActive = true,
                                failoverActive = true,
                                summary = "服务端不可达，已自动接管本机直连邮箱",
                            )
                        )
                    }

                    val disconnectedSince = serverDisconnectedSinceElapsedMsFlow.value
                        ?: fallbackDisconnectedSinceElapsedMs
                        ?: nowElapsed.also { fallbackDisconnectedSinceElapsedMs = it }
                    val disconnectedForMs = (nowElapsed - disconnectedSince).coerceAtLeast(0L)

                    if (disconnectedForMs < failoverDisconnectThresholdMs) {
                        val waitMs = (failoverDisconnectThresholdMs - disconnectedForMs).coerceAtLeast(50L)
                        scheduleReevalLocked(waitMs)
                        return applyDecisionLocked(
                            CoexistenceStatus(
                                mode = mode,
                                decision = CoexistenceDecision.PAUSED_BY_SERVER,
                                localImapActive = false,
                                failoverActive = false,
                                summary = "服务端短暂断开，等待确认后再决定是否启用本机接管",
                            )
                        )
                    }

                    // Disconnected >= 35s: probe `/api/v1/health` before failover so Doze sleep jumps
                    // NEVER falsely spin up duplicate IMAP connections while the server is actually reachable!
                    val reachable = runCatching { probeServerReachable() }.getOrDefault(false)

                    // Re-check live inputs after suspending probe in case state changed mid-flight.
                    if (hasEnabledLocalImapFlow?.value == false ||
                        coexistenceModeFlow.value != LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED ||
                        !hasPairedServerFlow.value ||
                        serverConnectionStateFlow.value == ServerSyncConnectionState.CONNECTED
                    ) {
                        scheduleReevalLocked(50L)
                        return _status.value
                    }

                    if (reachable) {
                        scheduleReevalLocked(failoverReprobeIntervalMs)
                        return applyDecisionLocked(
                            CoexistenceStatus(
                                mode = mode,
                                decision = CoexistenceDecision.PAUSED_BY_SERVER,
                                localImapActive = false,
                                failoverActive = false,
                                summary = "服务端健康检查仍可达，保持等待重连（未重复建立本机邮箱连接）",
                            )
                        )
                    }

                    return applyDecisionLocked(
                        CoexistenceStatus(
                            mode = mode,
                            decision = CoexistenceDecision.RUNNING_FAILOVER,
                            localImapActive = true,
                            failoverActive = true,
                            summary = "服务端持续不可达，已自动启用本机直连邮箱接管",
                        )
                    )
                }
            }
        }
    }

    private suspend fun applyDecisionLocked(next: CoexistenceStatus): CoexistenceStatus {
        _status.value = next
        val wantPaused = !next.localImapActive
        if (lastAppliedActive != next.localImapActive || localImapManager.isPausedByServer != wantPaused) {
            lastAppliedActive = next.localImapActive
            localImapManager.setPausedByServerAndAwait(wantPaused)
        }
        return next
    }

    private fun cancelScheduledTimerLocked() {
        scheduledTimerJob?.cancel()
        scheduledTimerJob = null
    }

    private fun scheduleReevalLocked(delayMs: Long) {
        scheduledTimerJob?.cancel()
        scheduledTimerJob = scope.launch {
            delay(delayMs.coerceAtLeast(10L))
            evaluateNow()
        }
    }

    companion object {
        const val DEFAULT_SERVER_STABILIZE_MS = 10_000L
        const val DEFAULT_FAILOVER_DISCONNECT_THRESHOLD_MS = 35_000L
        const val DEFAULT_FAILOVER_REPROBE_INTERVAL_MS = 15_000L
    }
}
