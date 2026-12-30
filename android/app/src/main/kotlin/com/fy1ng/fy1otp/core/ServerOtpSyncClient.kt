package com.fy1ng.fy1otp.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Serializable
private data class WsEnvelope(
    val type: String = "",
    val seq: Long = 0L,
    val data: JsonElement? = null,
    val serverTime: String = "",
)

@Serializable
private data class WsSnapshotPayload(
    val otps: List<ServerOtpDto> = emptyList(),
)

/**
 * Manages the reverse-push WebSocket lifecycle against the paired Fy1OTP server.
 *
 * Key invariants:
 * - Authenticates strictly via `Authorization: Bearer <token>` header (never URL query params).
 * - Sends JSON `{"type":"ping"}` every 25s with a 10s pong timeout and Doze sleep-gap awareness
 *   (never falsely tears down a healthy socket solely because `elapsedRealtime` jumped during Doze).
 * - Tracks `lastSeq` across ALL `seq > 0` hub events (`device.updated`, `account.status`, `otp.*`, etc.);
 *   on any genuine seq gap or regression, closes & reconnects WS for a fresh atomic `snapshot`.
 * - Filters `usedAt != null` on both `snapshot` and `otp.new`.
 * - Exposes `connectionState`, `disconnectedSinceElapsedMs`, `reconnectNow(reason)`, and fast 2.5s
 *   `probeServerReachable()` for local IMAP anti-conflict coexistence.
 */
class ServerOtpSyncClient(
    private val credentialStore: CredentialStore,
    private val apiClient: Fy1OtpApiClient,
    private val incomingOtpHub: IncomingOtpHub,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val pongTimeoutMs: Long = DEFAULT_PONG_TIMEOUT_MS,
    private val wakePongTimeoutMs: Long = DEFAULT_WAKE_PONG_TIMEOUT_MS,
    private val reconnectDelaysMs: LongArray = DEFAULT_RECONNECT_DELAYS_MS,
    private val hasSmsCapturePermissionProvider: () -> Boolean = { true },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val stateLock = Any()
    private val started = AtomicBoolean(false)

    private var observerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null

    private var sessionGen: Long = 0L
    private var activeWebSocket: WebSocket? = null
    private var activeCred: PairedServerCredentials? = null
    private var lastSeq: Long? = null
    private var hasCompletedInitialSnapshot: Boolean = false
    private var reconnectAttempt: Int = 0
    private var authErrorBlockedCred: PairedServerCredentials? = null
    private var pendingPongWaiter: CompletableDeferred<Boolean>? = null

    private val _lastPongElapsedMs = AtomicLong(0L)
    val lastPongElapsedMs: Long
        get() = _lastPongElapsedMs.get()

    private val _connectionState = MutableStateFlow(ServerSyncConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ServerSyncConnectionState> = _connectionState.asStateFlow()

    private val _disconnectedSinceElapsedMs = MutableStateFlow<Long?>(null)
    val disconnectedSinceElapsedMs: StateFlow<Long?> = _disconnectedSinceElapsedMs.asStateFlow()

    fun start() {
        if (!started.compareAndSet(false, true)) {
            syncDesiredState()
            return
        }
        syncDesiredState()
        observerJob = appScope.launch {
            combine(
                credentialStore.credentials,
                credentialStore.preferences,
            ) { cred, prefs -> cred to prefs.reversePushEnabled }
                .collect {
                    syncDesiredState()
                }
        }
    }

    fun stop() {
        started.set(false)
        val wsToClose: WebSocket?
        synchronized(stateLock) {
            observerJob?.cancel()
            observerJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            clearPendingPongWaiterLocked(alive = false)

            sessionGen++
            wsToClose = activeWebSocket
            activeWebSocket = null
            activeCred = null
            authErrorBlockedCred = null
            lastSeq = null
            hasCompletedInitialSnapshot = false
            reconnectAttempt = 0
            _connectionState.value = ServerSyncConnectionState.DISCONNECTED
            _disconnectedSinceElapsedMs.value = null
        }
        wsToClose?.close(1000, "client_stopped")
    }

    /**
     * Re-evaluates credentials and `reversePushEnabled` to connect, reconfigure, or tear down cleanly.
     */
    fun syncDesiredState() {
        val cred = credentialStore.credentials.value
        val prefs = credentialStore.preferences.value
        val shouldRun = RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, cred != null)

        if (!shouldRun || cred == null) {
            val wsToClose: WebSocket?
            synchronized(stateLock) {
                heartbeatJob?.cancel()
                heartbeatJob = null
                reconnectJob?.cancel()
                reconnectJob = null
                clearPendingPongWaiterLocked(alive = false)

                sessionGen++
                wsToClose = activeWebSocket
                activeWebSocket = null
                activeCred = null
                authErrorBlockedCred = null
                lastSeq = null
                hasCompletedInitialSnapshot = false
                reconnectAttempt = 0
                _connectionState.value = ServerSyncConnectionState.DISCONNECTED
                _disconnectedSinceElapsedMs.value = if (cred == null) {
                    null
                } else {
                    _disconnectedSinceElapsedMs.value ?: clock.elapsedRealtimeMs()
                }
            }
            wsToClose?.close(1000, "reverse_push_disabled")
            incomingOtpHub.clearServerOtps()
            return
        }

        var needConnect = false
        var wsToCancel: WebSocket? = null
        var clearedOldServer = false

        synchronized(stateLock) {
            val credChanged = activeCred != null && activeCred != cred
            if (credChanged) {
                sessionGen++
                wsToCancel = activeWebSocket
                activeWebSocket = null
                heartbeatJob?.cancel()
                heartbeatJob = null
                reconnectJob?.cancel()
                reconnectJob = null
                clearPendingPongWaiterLocked(alive = false)
                lastSeq = null
                hasCompletedInitialSnapshot = false
                reconnectAttempt = 0
                authErrorBlockedCred = null
                clearedOldServer = true
                needConnect = true
            } else if (authErrorBlockedCred == cred) {
                // Stay paused in AUTH_ERROR until credentials change or explicit reconnectNow().
                needConnect = false
            } else if (activeWebSocket == null && reconnectJob?.isActive != true) {
                needConnect = true
            }
        }

        wsToCancel?.cancel()
        if (clearedOldServer) {
            incomingOtpHub.clearServerOtps()
        }
        if (needConnect) {
            connectInternal(cred = cred, forceDirectNoProxy = false)
        }
    }

    /**
     * Immediately drops any stale socket/backoff timer and reconnects (called on NetworkCallback
     * topology transitions or user manual retry).
     */
    fun reconnectNow(reason: String) {
        val cred = credentialStore.credentials.value
        val prefs = credentialStore.preferences.value
        if (!RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, cred != null) || cred == null) {
            syncDesiredState()
            return
        }

        apiClient.evictAllConnections()
        val wsToCancel: WebSocket?
        synchronized(stateLock) {
            heartbeatJob?.cancel()
            heartbeatJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            clearPendingPongWaiterLocked(alive = false)

            sessionGen++
            wsToCancel = activeWebSocket
            activeWebSocket = null
            lastSeq = null
            reconnectAttempt = 0
            authErrorBlockedCred = null
            if (_disconnectedSinceElapsedMs.value == null && _connectionState.value != ServerSyncConnectionState.CONNECTED) {
                _disconnectedSinceElapsedMs.value = clock.elapsedRealtimeMs()
            } else if (_connectionState.value == ServerSyncConnectionState.CONNECTED) {
                _disconnectedSinceElapsedMs.value = clock.elapsedRealtimeMs()
            }
            _connectionState.value = ServerSyncConnectionState.DISCONNECTED
        }
        wsToCancel?.cancel()
        connectInternal(cred = cred, forceDirectNoProxy = false)
    }

    /**
     * Triggered on device wake (screen on, unlock, exiting Doze, or Tier 2 keepalive alarm):
     * - If currently connected, actively sends a live ping/pong probe and immediately reconnects if dead.
     * - If disconnected or waiting in backoff, bypasses backoff and reconnects immediately.
     */
    suspend fun wakeAndVerifyConnection(reason: String) {
        val cred = credentialStore.credentials.value
        val prefs = credentialStore.preferences.value
        if (!RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, cred != null) || cred == null) {
            syncDesiredState()
            return
        }
        val pair: Pair<Long, WebSocket>? = synchronized(stateLock) {
            if (_connectionState.value == ServerSyncConnectionState.CONNECTED && activeWebSocket != null) {
                sessionGen to activeWebSocket!!
            } else if (_connectionState.value == ServerSyncConnectionState.AUTH_ERROR) {
                return
            } else {
                null
            }
        }
        if (pair == null) {
            reconnectNow(reason)
            return
        }
        val (gen, ws) = pair
        // Use short wakePongTimeoutMs (3.5s) well below BroadcastReceiver's 8.5s goAsync() budget
        // so silent NAT half-open sockets reliably trigger forceReconnectSession before timeout!
        val alive = sendPingAndAwaitPong(
            myGen = gen,
            ws = ws,
            timeoutMs = wakePongTimeoutMs,
            allowSleepGapGrace = false,
        )
        if (!alive && isCurrentSession(gen)) {
            forceReconnectSession(gen, ws)
        }
    }

    /**
     * Fast 2.5s `/api/v1/health` probe used by Local IMAP coexistence failover to verify
     * whether the paired server is genuinely unreachable before starting local IMAP workers.
     */
    suspend fun probeServerReachable(): Boolean {
        val cred = credentialStore.credentials.value ?: return false
        val validated = (EndpointPolicy.validate(cred.origin) as? EndpointValidationResult.Valid)
            ?.endpoint ?: return false
        val res = withTimeoutOrNull(HEALTH_PROBE_TIMEOUT_MS) {
            apiClient.checkHealth(validated, speed = ProbeSpeed.REACHABILITY_2500MS)
        }
        return res?.isSuccess == true
    }

    private fun connectInternal(
        cred: PairedServerCredentials,
        forceDirectNoProxy: Boolean,
    ) {
        val myGen: Long
        synchronized(stateLock) {
            val latestCred = credentialStore.credentials.value
            val latestPrefs = credentialStore.preferences.value
            if (!RuntimeLifecyclePolicy.shouldRunReverseWs(latestPrefs, latestCred != null) || latestCred != cred) {
                return
            }
            heartbeatJob?.cancel()
            heartbeatJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            clearPendingPongWaiterLocked(alive = false)

            sessionGen++
            myGen = sessionGen
            activeCred = cred
            lastSeq = null
            _connectionState.value = ServerSyncConnectionState.CONNECTING
            if (_disconnectedSinceElapsedMs.value == null) {
                _disconnectedSinceElapsedMs.value = clock.elapsedRealtimeMs()
            }
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val accepted = synchronized(stateLock) {
                    if (myGen != sessionGen) {
                        false
                    } else {
                        reconnectAttempt = 0
                        _lastPongElapsedMs.set(clock.elapsedRealtimeMs())
                        _connectionState.value = ServerSyncConnectionState.CONNECTED
                        _disconnectedSinceElapsedMs.value = null
                        startHeartbeatLocked(myGen, webSocket)
                        true
                    }
                }
                if (!accepted) {
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleInboundText(myGen, webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketTerminated(
                    myGen = myGen,
                    cred = cred,
                    httpStatusCode = null,
                    error = null,
                    alreadyForcedDirect = forceDirectNoProxy,
                )
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleSocketTerminated(
                    myGen = myGen,
                    cred = cred,
                    httpStatusCode = response?.code,
                    error = t,
                    alreadyForcedDirect = forceDirectNoProxy,
                )
            }
        }

        val openRes = apiClient.openWebSocket(
            credentials = cred,
            listener = listener,
            forceDirectNoProxy = forceDirectNoProxy,
            deviceId = credentialStore.preferences.value.deviceId,
            smsMonitoring = isSmsMonitoringEffective(),
        )
        openRes.fold(
            onSuccess = { ws ->
                val keep = synchronized(stateLock) {
                    if (myGen != sessionGen) {
                        false
                    } else {
                        activeWebSocket = ws
                        true
                    }
                }
                if (!keep) {
                    ws.cancel()
                }
            },
            onFailure = { err ->
                handleSocketTerminated(
                    myGen = myGen,
                    cred = cred,
                    httpStatusCode = null,
                    error = err,
                    alreadyForcedDirect = forceDirectNoProxy,
                )
            }
        )
    }

    private fun startHeartbeatLocked(myGen: Long, ws: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = appScope.launch {
            while (isActive) {
                delay(pingIntervalMs)
                if (!isCurrentSession(myGen)) return@launch

                val pongArrived = sendPingAndAwaitPong(myGen, ws)
                if (!isCurrentSession(myGen)) return@launch
                if (!pongArrived) {
                    forceReconnectSession(myGen, ws)
                    return@launch
                }
            }
        }
    }

    private fun clearPendingPongWaiterLocked(alive: Boolean) {
        val prev = pendingPongWaiter
        pendingPongWaiter = null
        prev?.complete(alive)
    }

    private fun isSmsMonitoringEffective(): Boolean {
        val prefs = credentialStore.preferences.value
        val hasValidCred = credentialStore.credentials.value != null &&
            credentialStore.keystoreError.value == null
        return RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(prefs, hasValidCred) &&
            hasSmsCapturePermissionProvider()
    }

    private fun getOrStartSingleflightPongWaiter(
        myGen: Long,
        ws: WebSocket,
        timeoutMs: Long,
    ): CompletableDeferred<Boolean>? {
        var createdNewWaiter = false
        val waiter: CompletableDeferred<Boolean> = synchronized(stateLock) {
            if (myGen != sessionGen) return null
            val existing = pendingPongWaiter
            if (existing != null && !existing.isCompleted) {
                // Single-flight coalesce concurrent heartbeat & wake probes without cancelling!
                existing
            } else {
                createdNewWaiter = true
                CompletableDeferred<Boolean>().also { pendingPongWaiter = it }
            }
        }
        if (!createdNewWaiter) return waiter

        val pingFrame = if (isSmsMonitoringEffective()) PING_JSON_SMS_ON else PING_JSON_SMS_OFF
        val sent = runCatching { ws.send(pingFrame) }.getOrDefault(false)
        if (!sent) {
            synchronized(stateLock) {
                if (pendingPongWaiter === waiter) pendingPongWaiter = null
            }
            waiter.complete(false)
            return waiter
        }

        // Host waiter expiry cleanup on appScope so cancelling ANY caller (e.g. BroadcastReceiver
        // goAsync() timeout) can NEVER leak an orphaned pendingPongWaiter or kill heartbeatJob!
        val boundedMs = timeoutMs.coerceAtLeast(100L)
        appScope.launch {
            delay(boundedMs)
            synchronized(stateLock) {
                if (pendingPongWaiter === waiter) pendingPongWaiter = null
            }
            if (!waiter.isCompleted) {
                waiter.complete(false)
            }
        }
        return waiter
    }

    private suspend fun sendPingAndAwaitPong(
        myGen: Long,
        ws: WebSocket,
        timeoutMs: Long = pongTimeoutMs,
        allowSleepGapGrace: Boolean = true,
    ): Boolean {
        // Allow one grace retry ONLY for periodic heartbeat if the CPU suspended across the pong wait (Doze gap).
        val maxAttempts = if (allowSleepGapGrace) 2 else 1
        for (probeAttempt in 0 until maxAttempts) {
            if (!isCurrentSession(myGen)) return false

            val pingSentElapsed = clock.elapsedRealtimeMs()
            val waiter = getOrStartSingleflightPongWaiter(
                myGen = myGen,
                ws = ws,
                timeoutMs = timeoutMs,
            ) ?: return false

            val gotReply = withTimeoutOrNull(timeoutMs) {
                waiter.await()
            } ?: false

            if (gotReply) {
                return true
            }

            val afterWaitElapsed = clock.elapsedRealtimeMs()
            val elapsedDelta = afterWaitElapsed - pingSentElapsed
            val sleepGapThreshold = timeoutMs + SLEEP_GAP_MARGIN_MS
            if (allowSleepGapGrace && probeAttempt == 0 && elapsedDelta > sleepGapThreshold) {
                // Device slept through the pong window; perform one fresh live ping before declaring dead.
                continue
            }
            return false
        }
        return false
    }

    private fun handleInboundText(myGen: Long, ws: WebSocket, rawText: String) {
        val nowElapsed = clock.elapsedRealtimeMs()
        val nowWall = clock.currentWallTimeMs()

        val env = try {
            json.decodeFromString(WsEnvelope.serializer(), rawText)
        } catch (_: Exception) {
            return
        }

        // Any valid server frame proves socket liveness.
        val waiterToComplete: CompletableDeferred<Boolean>? = synchronized(stateLock) {
            if (myGen != sessionGen) return
            _lastPongElapsedMs.set(nowElapsed)
            pendingPongWaiter?.also { pendingPongWaiter = null }
        }
        waiterToComplete?.complete(true)

        when (env.type) {
            "pong" -> return
            "snapshot" -> {
                val snap = try {
                    if (env.data != null) {
                        json.decodeFromJsonElement(WsSnapshotPayload.serializer(), env.data)
                    } else {
                        WsSnapshotPayload()
                    }
                } catch (_: Exception) {
                    WsSnapshotPayload()
                }
                val isFirst: Boolean = synchronized(stateLock) {
                    if (myGen != sessionGen) return
                    lastSeq = env.seq
                    val first = !hasCompletedInitialSnapshot
                    hasCompletedInitialSnapshot = true
                    first
                }
                val serverNowMs = parseIsoTimestampMs(env.serverTime) ?: nowWall
                val defaultTtlSec = credentialStore.credentials.value?.serverOtpTtlSeconds ?: 300
                val mapped = snap.otps.mapNotNull { dto ->
                    if (dto.usedAt != null) return@mapNotNull null
                    mapServerOtpDto(
                        dto = dto,
                        serverNowMs = serverNowMs,
                        localWallMs = nowWall,
                        localElapsedMs = nowElapsed,
                        defaultTtlSec = defaultTtlSec,
                    )
                }
                val currentDeviceId = credentialStore.preferences.value.deviceId
                incomingOtpHub.applyServerSnapshot(
                    items = mapped,
                    isFirstSnapshot = isFirst,
                    currentDeviceId = currentDeviceId,
                )
                return
            }
        }

        // Strictly validate monotonic sequence number across ALL seq > 0 events
        // (`device.updated`, `account.status`, `otp.*`, etc.).
        if (env.seq > 0L) {
            val seqOk = synchronized(stateLock) {
                if (myGen != sessionGen) return
                val prev = lastSeq
                if (prev == null || env.seq != prev + 1L) {
                    false
                } else {
                    lastSeq = env.seq
                    true
                }
            }
            if (!seqOk) {
                // Genuine gap or regression -> close & reconnect WS for a fresh atomic snapshot.
                forceReconnectSession(myGen, ws)
                return
            }
        }

        when (env.type) {
            "otp.new" -> {
                val dataElem = env.data ?: return
                val dto = try {
                    json.decodeFromJsonElement(ServerOtpDto.serializer(), dataElem)
                } catch (_: Exception) {
                    return
                }
                if (dto.usedAt != null) {
                    if (dto.id.isNotBlank()) {
                        incomingOtpHub.onServerOtpRemoved(dto.id)
                    }
                    return
                }
                val serverNowMs = parseIsoTimestampMs(env.serverTime) ?: nowWall
                val defaultTtlSec = credentialStore.credentials.value?.serverOtpTtlSeconds ?: 300
                val mapped = mapServerOtpDto(
                    dto = dto,
                    serverNowMs = serverNowMs,
                    localWallMs = nowWall,
                    localElapsedMs = nowElapsed,
                    defaultTtlSec = defaultTtlSec,
                ) ?: return
                val currentDeviceId = credentialStore.preferences.value.deviceId
                incomingOtpHub.onServerOtpNew(mapped, currentDeviceId)
            }

            "otp.used", "otp.deleted" -> {
                val id = extractIdField(env.data)
                if (!id.isNullOrBlank()) {
                    incomingOtpHub.onServerOtpRemoved(id)
                }
            }

            "otp.cleared" -> {
                incomingOtpHub.onServerCleared()
            }
        }
    }

    private fun forceReconnectSession(myGen: Long, ws: WebSocket) {
        val credToReconnect: PairedServerCredentials? = synchronized(stateLock) {
            if (myGen != sessionGen) return
            heartbeatJob?.cancel()
            heartbeatJob = null
            clearPendingPongWaiterLocked(alive = false)

            sessionGen++
            activeWebSocket = null
            lastSeq = null
            _connectionState.value = ServerSyncConnectionState.DISCONNECTED
            if (_disconnectedSinceElapsedMs.value == null) {
                _disconnectedSinceElapsedMs.value = clock.elapsedRealtimeMs()
            }
            val latestCred = credentialStore.credentials.value
            val latestPrefs = credentialStore.preferences.value
            if (RuntimeLifecyclePolicy.shouldRunReverseWs(latestPrefs, latestCred != null)) {
                latestCred
            } else {
                null
            }
        }
        ws.cancel()
        if (credToReconnect != null) {
            connectInternal(cred = credToReconnect, forceDirectNoProxy = false)
        }
    }

    private fun handleSocketTerminated(
        myGen: Long,
        cred: PairedServerCredentials,
        httpStatusCode: Int?,
        error: Throwable?,
        alreadyForcedDirect: Boolean,
    ) {
        val isAuthFailure = httpStatusCode == 401 || httpStatusCode == 403
        val shouldRetryDirectNoProxy = !alreadyForcedDirect &&
            !isAuthFailure &&
            error != null &&
            apiClient.shouldUseDirectNoProxyFallbackForHttps(cred, error)

        var delayMsToSchedule: Long? = null
        var scheduledGen: Long = 0L
        synchronized(stateLock) {
            if (myGen != sessionGen) return
            sessionGen++
            scheduledGen = sessionGen
            heartbeatJob?.cancel()
            heartbeatJob = null
            clearPendingPongWaiterLocked(alive = false)
            activeWebSocket = null
            lastSeq = null

            val latestCred = credentialStore.credentials.value
            val latestPrefs = credentialStore.preferences.value
            if (!RuntimeLifecyclePolicy.shouldRunReverseWs(latestPrefs, latestCred != null) || latestCred != cred) {
                _connectionState.value = ServerSyncConnectionState.DISCONNECTED
                if (latestCred == null) {
                    _disconnectedSinceElapsedMs.value = null
                }
                return
            }

            if (_disconnectedSinceElapsedMs.value == null) {
                _disconnectedSinceElapsedMs.value = clock.elapsedRealtimeMs()
            }

            if (isAuthFailure) {
                authErrorBlockedCred = cred
                _connectionState.value = ServerSyncConnectionState.AUTH_ERROR
                return
            }

            _connectionState.value = ServerSyncConnectionState.DISCONNECTED
            if (!shouldRetryDirectNoProxy) {
                val idx = reconnectAttempt.coerceAtMost(reconnectDelaysMs.lastIndex)
                delayMsToSchedule = reconnectDelaysMs[idx]
                reconnectAttempt++
            }
        }

        if (shouldRetryDirectNoProxy) {
            connectInternal(cred = cred, forceDirectNoProxy = true)
            return
        }

        val waitMs = delayMsToSchedule ?: return
        synchronized(stateLock) {
            if (scheduledGen != sessionGen) return
            reconnectJob?.cancel()
            reconnectJob = appScope.launch {
                delay(waitMs)
                val shouldProceed = synchronized(stateLock) { scheduledGen == sessionGen }
                if (shouldProceed) {
                    connectInternal(cred = cred, forceDirectNoProxy = false)
                }
            }
        }
    }

    private fun isCurrentSession(myGen: Long): Boolean = synchronized(stateLock) {
        myGen == sessionGen
    }

    private fun extractIdField(data: JsonElement?): String? {
        val obj = data as? JsonObject ?: return null
        return obj["id"]?.jsonPrimitive?.contentOrNull?.trim()
    }

    private fun mapServerOtpDto(
        dto: ServerOtpDto,
        serverNowMs: Long,
        localWallMs: Long,
        localElapsedMs: Long,
        defaultTtlSec: Int,
    ): IncomingOtp? {
        val cleanId = dto.id.trim()
        val cleanCode = dto.code.trim()
        if (cleanId.isEmpty() || cleanCode.isEmpty()) return null

        val serverReceivedMs = parseIsoTimestampMs(dto.receivedAt)
        val serverExpiresMs = parseIsoTimestampMs(dto.expiresAt)

        val remainingMs = if (serverExpiresMs != null) {
            serverExpiresMs - serverNowMs
        } else {
            defaultTtlSec.coerceIn(60, 900) * 1_000L
        }
        if (remainingMs <= 0L) return null

        val ageMs = if (serverReceivedMs != null) {
            (serverNowMs - serverReceivedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val localReceivedWallMs = if (serverReceivedMs != null) {
            localWallMs - ageMs
        } else {
            localWallMs
        }
        val localExpiresWallMs = localWallMs + remainingMs
        val localExpiresElapsedMs = localElapsedMs + remainingMs

        return IncomingOtp(
            id = cleanId,
            code = cleanCode,
            channel = dto.channel.trim().lowercase().ifEmpty { "sms" },
            issuer = dto.issuer.trim(),
            sourceLabel = dto.sourceLabel.trim(),
            sender = dto.sender.trim(),
            snippet = dto.snippet.trim(),
            simulated = dto.simulated,
            fromSpam = dto.fromSpam,
            sourceDeviceId = dto.sourceDeviceId.trim(),
            source = IncomingOtpSource.SERVER_WS,
            receivedAtWallMs = localReceivedWallMs,
            expiresAtWallMs = localExpiresWallMs,
            expiresAtElapsedMs = localExpiresElapsedMs,
            localImapRef = null,
        )
    }

    private fun parseIsoTimestampMs(raw: String): Long? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        return try {
            OffsetDateTime.parse(s).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                Instant.parse(s).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    companion object {
        const val DEFAULT_PING_INTERVAL_MS = 25_000L
        const val DEFAULT_PONG_TIMEOUT_MS = 10_000L
        const val DEFAULT_WAKE_PONG_TIMEOUT_MS = 3_500L
        const val HEALTH_PROBE_TIMEOUT_MS = 2_500L
        private const val SLEEP_GAP_MARGIN_MS = 15_000L
        private const val PING_JSON_SMS_ON = """{"type":"ping","smsMonitoring":true}"""
        private const val PING_JSON_SMS_OFF = """{"type":"ping","smsMonitoring":false}"""
        val DEFAULT_RECONNECT_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
    }
}
