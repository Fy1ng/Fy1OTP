package com.fy1ng.fy1otp.imap

import com.fy1ng.fy1otp.core.ImapWorkerState
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IncomingOtpSource
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapAccountStatus
import com.fy1ng.fy1otp.core.LocalImapAuthType
import com.fy1ng.fy1otp.core.LocalImapMailRef
import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.OtpExtractor
import com.fy1ng.fy1otp.core.SystemMonotonicClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

data class LocalImapWorkerTuning(
    val connectTimeoutMs: Int = 10_000,
    val commandTimeoutMs: Int = 15_000,
    val idleSegmentTimeoutMs: Long = 4 * 60 * 1000L,
    val idleDoneTimeoutMs: Long = 12_000L,
    val pollFallbackIntervalMs: Long = 20_000L,
    val spamCheckIntervalMs: Long = 15_000L,
    val unreliableIdleRefreshIntervalMs: Long = 15_000L,
    val initialBackoffMs: Long = 2_000L,
    val maxBackoffMs: Long = 60_000L,
    val backoffJitterMaxMs: Long = 1_000L,
    val healthySessionThresholdMs: Long = 30_000L,
    val silentReconnectDelayMs: Long = 250L,
    val silentReconnectJitterMaxMs: Long = 250L,
    val silentReconnectGraceMs: Long = 2_500L,
    val startupCatchupMaxMsgs: Int = 5,
    val startupCatchupWindowMs: Long = 120_000L,
    val inlineBodyMaxBytes: Int = 131_072,
    val fallbackBodyMaxBytes: Int = 262_144,
    val defaultOtpTtlSeconds: Int = 300,
    val maxSeenUidsPerMailbox: Int = 512,
)

/**
 * Strictly RAM-only per-mailbox UID cursor. Never persisted to disk.
 */
internal class ImapCursorState(
    private val maxSeenCache: Int = 512,
) {
    var uidValidity: Long = 0L
        private set
    var lastProcessedUid: Long = 0L
        private set
    private val seenUids = HashSet<Long>()
    var initialized: Boolean = false

    fun reset(newUidValidity: Long) {
        uidValidity = newUidValidity
        lastProcessedUid = 0L
        seenUids.clear()
        initialized = false
    }

    fun isSeen(uid: Long): Boolean = uid in seenUids

    fun markSeen(uid: Long) {
        if (uid <= 0L) return
        seenUids.add(uid)
        if (uid > lastProcessedUid) {
            lastProcessedUid = uid
        }
        if (seenUids.size > maxSeenCache) {
            val sorted = seenUids.sorted()
            val pruneCount = sorted.size / 2
            for (i in 0 until pruneCount) {
                seenUids.remove(sorted[i])
            }
        }
    }
}

private data class CursorKey(
    val accountId: String,
    val imapHost: String,
    val email: String,
    val mailbox: String,
)

/**
 * Per-account pure-Kotlin IMAP worker supervisor:
 * - Zero OTP/email/UID disk persistence (UID watermarks live strictly in RAM).
 * - Exponential backoff with jitter; halts on `AUTH_ERROR` until credentials are edited or manually retried.
 * - Immediate socket abort & fast reconnect on `onNetworkTopologyChanged()`.
 * - 4-way validated mark-read (`\Seen`) queue verifying `accountVersion`, `mailbox`, `uidValidity`,
 *   `!selectedReadOnly`, AND `autoMarkEligible && account.markReadOnCopy`.
 * - Optional single-connection spam folder monitoring (`monitorSpam == true`) with zero extra sockets.
 */
class LocalImapManager(
    private val accountStore: LocalImapAccountStore,
    private val onOtpExtracted: (IncomingOtp) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val socketConnector: ImapSocketConnector = DefaultImapSocketConnector,
    private val oauthClient: MicrosoftOAuthClient = MicrosoftOAuthClient(),
    private val tuning: LocalImapWorkerTuning = LocalImapWorkerTuning(),
    startPaused: Boolean = false,
) {
    private val syncMutex = Mutex()
    private val oauthRefreshMutex = Mutex()
    private val oauthRefreshFlights = HashMap<String, CompletableDeferred<Result<MicrosoftOAuthTokenResult>>>()
    private val workers = ConcurrentHashMap<String, AccountWorkerHandle>()
    private val cursors = ConcurrentHashMap<CursorKey, ImapCursorState>()

    @Volatile
    private var pausedByServer: Boolean = startPaused

    val isPausedByServer: Boolean
        get() = pausedByServer

    @Volatile
    private var stopped: Boolean = false

    private val _statuses = MutableStateFlow<Map<String, LocalImapAccountStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, LocalImapAccountStatus>> = _statuses.asStateFlow()

    private val observeJob: Job = scope.launch {
        accountStore.accounts.collectLatest {
            reconcileNow()
        }
    }

    fun statusOf(accountId: String): LocalImapAccountStatus {
        return _statuses.value[accountId] ?: LocalImapAccountStatus(
            accountId = accountId,
            state = ImapWorkerState.DISABLED,
        )
    }

    fun setPausedByServer(paused: Boolean) {
        pausedByServer = paused
        scope.launch { reconcileNow() }
    }

    suspend fun setPausedByServerAndAwait(paused: Boolean) {
        pausedByServer = paused
        reconcileNow()
    }

    fun syncNow() {
        scope.launch { reconcileNow() }
    }

    suspend fun reconcileNow() {
        syncMutex.withLock {
            if (stopped) return
            val accounts = accountStore.accounts.value
            val desiredById = accounts.associateBy { it.id }

            // Stop workers for removed, disabled, paused, or version-changed accounts.
            val toStop = ArrayList<AccountWorkerHandle>()
            for ((id, handle) in workers.entries.toList()) {
                val desired = desiredById[id]
                val shouldStop = pausedByServer ||
                    desired == null ||
                    !desired.enabled ||
                    desired.version != handle.account.version
                if (shouldStop) {
                    workers.remove(id)
                    toStop.add(handle)
                }
            }

            // Prune RAM cursors for removed or re-targeted accounts.
            for (key in cursors.keys.toList()) {
                if (key.accountId !in desiredById) {
                    cursors.remove(key)
                } else {
                    val acc = desiredById[key.accountId]!!
                    if (!key.imapHost.equals(acc.imapHost, ignoreCase = true) ||
                        !key.email.equals(acc.email, ignoreCase = true)
                    ) {
                        cursors.remove(key)
                    }
                }
            }

            for (handle in toStop) {
                handle.stopAndJoin()
            }

            // Prepare new workers first, update statuses atomically, and start new workers AFTERWARD
            // so fast-completing workers (e.g. immediate AUTH_ERROR or IDLE) can never be clobbered to CONNECTING.
            val handlesToStart = ArrayList<AccountWorkerHandle>()
            val newAccountIds = HashSet<String>()
            for (acc in accounts) {
                if (acc.enabled && !pausedByServer && workers[acc.id] == null) {
                    val handle = AccountWorkerHandle(acc)
                    workers[acc.id] = handle
                    handlesToStart.add(handle)
                    newAccountIds.add(acc.id)
                }
            }

            _statuses.update { current ->
                val nextStatuses = LinkedHashMap<String, LocalImapAccountStatus>(accounts.size)
                for (acc in accounts) {
                    when {
                        !acc.enabled -> {
                            nextStatuses[acc.id] = LocalImapAccountStatus(
                                accountId = acc.id,
                                state = ImapWorkerState.DISABLED,
                            )
                        }
                        pausedByServer -> {
                            nextStatuses[acc.id] = LocalImapAccountStatus(
                                accountId = acc.id,
                                state = ImapWorkerState.PAUSED_BY_SERVER,
                            )
                        }
                        acc.id in newAccountIds -> {
                            nextStatuses[acc.id] = LocalImapAccountStatus(
                                accountId = acc.id,
                                state = ImapWorkerState.CONNECTING,
                            )
                        }
                        else -> {
                            nextStatuses[acc.id] = current[acc.id] ?: LocalImapAccountStatus(
                                accountId = acc.id,
                                state = ImapWorkerState.CONNECTING,
                            )
                        }
                    }
                }
                nextStatuses
            }

            for (handle in handlesToStart) {
                handle.start()
            }
        }
    }

    /**
     * Immediately wakes a worker (including retrying an `AUTH_ERROR` worker on explicit manual check).
     */
    fun checkNow(accountId: String): Boolean {
        val handle = workers[accountId] ?: return false
        handle.triggerManualCheck()
        return true
    }

    fun checkAllNow(): Int {
        val snapshot = workers.values.toList()
        for (handle in snapshot) {
            handle.triggerManualCheck()
        }
        return snapshot.size
    }

    /**
     * Immediately aborts stale TCP sockets across all active IMAP workers on Wi-Fi <-> 5G transition
     * so reconnects happen in seconds instead of waiting for OS TCP keepalive timeouts.
     */
    fun onNetworkTopologyChanged() {
        for (handle in workers.values) {
            handle.resetSocketForNetworkChange()
        }
    }

    /**
     * Non-blocking enqueue for 4-way validated `\Seen` mark-read when the user copies a local IMAP OTP.
     */
    fun enqueueMarkRead(ref: LocalImapMailRef): Boolean {
        if (!ref.autoMarkEligible || ref.uid <= 0L || ref.uidValidity <= 0L) return false
        val handle = workers[ref.accountId] ?: return false
        if (handle.account.version != ref.accountVersion) return false
        if (!handle.account.markReadOnCopy) return false
        return handle.enqueueMarkRead(ref)
    }

    /**
     * One-shot read-only connection diagnostic helper (`EXAMINE` only, never modifies `\Seen`).
     * Supports both Password (`LOGIN`) and Microsoft OAuth2 (`AUTHENTICATE XOAUTH2`).
     */
    suspend fun testConnection(config: LocalImapAccountConfig): Result<String> =
        withContext(Dispatchers.IO) {
            val host = config.imapHost.trim()
            val email = config.email.trim()
            val mailbox = config.mailbox.trim().ifEmpty { "INBOX" }
            if (host.isEmpty() || email.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("请完整填写邮箱地址和 IMAP 服务器"))
            }
            if (config.authType == LocalImapAuthType.OAUTH_MICROSOFT) {
                if (!config.hasOAuthCredentials) {
                    return@withContext Result.failure(IllegalArgumentException("请先完成微软 OAuth2 授权"))
                }
            } else if (config.password.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("请完整填写邮箱地址、IMAP 服务器和授权码"))
            }
            val activeTestClient = AtomicReference<DirectImapClient?>(null)
            try {
                withTimeout(25_000L) {
                    val c = connectAndAuthenticate(
                        config = config,
                        persistOAuthRefresh = config.id.isNotBlank(),
                        onClientOpened = { opened -> activeTestClient.set(opened) },
                    )
                    c.refreshCapabilities()
                    if (ImapProviderPresets.shouldSendImapId(host, config.sendImapId)) {
                        c.sendImapId()
                    }
                    val sel = c.selectMailbox(mailbox, readOnly = true)
                    val mode = if (c.supportsIdle) "实时推送 IDLE" else "轮询模式"
                    c.logoutQuietly()
                    Result.success("连接成功 ($mode, 收件箱共 ${sel.numMessages} 封邮件, 未修改任何已读状态)")
                }
            } catch (e: CancellationException) {
                activeTestClient.get()?.closeQuietly()
                throw e
            } catch (e: ImapAuthException) {
                activeTestClient.get()?.closeQuietly()
                Result.failure(e)
            } catch (e: Exception) {
                activeTestClient.get()?.closeQuietly()
                val msg = e.message?.take(120)?.ifBlank { null } ?: "无法连接到 IMAP 服务器"
                Result.failure(IOException("连接测试失败: $msg", e))
            }
        }

    private suspend fun refreshOAuthTokenSingleflight(
        accountId: String,
        accountVersion: Long,
        clientId: String,
        refreshToken: String,
    ): Result<MicrosoftOAuthTokenResult> {
        val flightKey = "$accountId:$accountVersion"
        val (flight, isLeader) = oauthRefreshMutex.withLock {
            val existing = oauthRefreshFlights[flightKey]
            if (existing != null) {
                existing to false
            } else {
                val created = CompletableDeferred<Result<MicrosoftOAuthTokenResult>>()
                oauthRefreshFlights[flightKey] = created
                created to true
            }
        }
        if (!isLeader) {
            return flight.await()
        }
        var completedOutcome: Result<MicrosoftOAuthTokenResult>? = null
        try {
            val refreshed = oauthClient.refreshAccessToken(
                clientId = clientId,
                refreshToken = refreshToken,
            )
            completedOutcome = refreshed.fold(
                onSuccess = { tok ->
                    if (accountId.isNotBlank()) {
                        // Persist refreshed tokens WITHOUT bumping account.version so active workers
                        // stay alive and in-memory LocalImapMailRef mark-read refs stay valid.
                        accountStore.updateOAuthTokens(
                            accountId = accountId,
                            expectedVersion = accountVersion,
                            accessToken = tok.accessToken,
                            refreshToken = tok.refreshToken,
                            expiresAtWallMs = tok.expiresAtWallMs,
                            bumpVersion = false,
                        )
                    }
                    Result.success(tok)
                },
                onFailure = { err -> Result.failure(err) },
            )
            return completedOutcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            completedOutcome = Result.failure(e)
            return completedOutcome
        } finally {
            withContext(NonCancellable) {
                oauthRefreshMutex.withLock {
                    oauthRefreshFlights.remove(flightKey, flight)
                }
            }
            if (!flight.isCompleted) {
                flight.complete(
                    completedOutcome ?: Result.failure(
                        MicrosoftOAuthTransientException("微软令牌刷新已中断，请重试")
                    )
                )
            }
        }
    }

    private suspend fun resolveOAuthAccessToken(
        config: LocalImapAccountConfig,
        forceRefresh: Boolean,
        persistToStore: Boolean,
    ): String {
        val effective = if (persistToStore && config.id.isNotBlank()) {
            val latest = accountStore.getAccount(config.id)
                ?: throw ImapDisconnectedException("邮箱账号已被移除")
            if (latest.version != config.version) {
                throw ImapDisconnectedException("邮箱账号配置已更新")
            }
            latest
        } else {
            config
        }

        val nowWall = clock.currentWallTimeMs()
        if (!forceRefresh &&
            effective.oauthAccessToken.isNotBlank() &&
            effective.oauthTokenExpiresAtMs > nowWall + OAUTH_REFRESH_SKEW_MS
        ) {
            return effective.oauthAccessToken
        }

        val refreshTok = effective.oauthRefreshToken.trim()
        if (refreshTok.isEmpty()) {
            if (!forceRefresh && effective.oauthAccessToken.isNotBlank()) {
                return effective.oauthAccessToken
            }
            throw ImapAuthException("微软授权已失效或缺少刷新令牌，请重新授权")
        }

        val res = if (persistToStore && effective.id.isNotBlank()) {
            refreshOAuthTokenSingleflight(
                accountId = effective.id,
                accountVersion = effective.version,
                clientId = effective.oauthClientId,
                refreshToken = refreshTok,
            )
        } else {
            oauthClient.refreshAccessToken(
                clientId = effective.oauthClientId,
                refreshToken = refreshTok,
            )
        }

        return res.getOrElse { err ->
            if (err is MicrosoftOAuthPermanentException) {
                throw ImapAuthException(err.message ?: "微软授权已失效，请重新授权", err)
            }
            throw IOException(err.message ?: "刷新微软授权令牌失败", err)
        }.accessToken
    }

    private suspend fun connectAndAuthenticate(
        config: LocalImapAccountConfig,
        persistOAuthRefresh: Boolean,
        onClientOpened: (DirectImapClient?) -> Unit,
    ): DirectImapClient {
        val host = config.imapHost.trim()
        val email = config.email.trim()

        if (config.authType != LocalImapAuthType.OAUTH_MICROSOFT) {
            val client = DirectImapClient.connect(
                host = host,
                port = config.imapPort,
                useTls = config.useTls,
                connectTimeoutMs = tuning.connectTimeoutMs,
                commandTimeoutMs = tuning.commandTimeoutMs,
                connector = socketConnector,
            )
            onClientOpened(client)
            try {
                client.awaitGreeting()
                client.login(email, config.password)
                return client
            } catch (e: Exception) {
                client.closeQuietly()
                onClientOpened(null)
                throw e
            }
        }

        // Microsoft XOAUTH2: attempt with current/auto-refreshed access token first;
        // if server rejects AUTHENTICATE XOAUTH2 once and we have a refresh token,
        // force-refresh ONCE and reconnect on a clean socket before entering AUTH_ERROR.
        var forceRefresh = false
        for (attempt in 0..1) {
            val accessToken = resolveOAuthAccessToken(
                config = config,
                forceRefresh = forceRefresh,
                persistToStore = persistOAuthRefresh,
            )
            val client = DirectImapClient.connect(
                host = host,
                port = config.imapPort,
                useTls = config.useTls,
                connectTimeoutMs = tuning.connectTimeoutMs,
                commandTimeoutMs = tuning.commandTimeoutMs,
                connector = socketConnector,
            )
            onClientOpened(client)
            try {
                client.awaitGreeting()
                client.authenticateXoauth2(email, accessToken)
                return client
            } catch (e: ImapAuthException) {
                client.closeQuietly()
                onClientOpened(null)
                val latest = if (persistOAuthRefresh && config.id.isNotBlank()) {
                    accountStore.getAccount(config.id)
                } else {
                    config
                }
                val canRetryWithRefresh = attempt == 0 &&
                    latest != null &&
                    (!persistOAuthRefresh || latest.version == config.version) &&
                    latest.oauthRefreshToken.isNotBlank()
                if (canRetryWithRefresh) {
                    forceRefresh = true
                    continue
                }
                throw e
            } catch (e: Exception) {
                client.closeQuietly()
                onClientOpened(null)
                throw e
            }
        }
        throw ImapAuthException("微软 OAuth2 认证失败，请重新授权")
    }

    fun stop() {
        stopped = true
        observeJob.cancel()
        val active = workers.values.toList()
        workers.clear()
        for (h in active) {
            h.stopNow()
        }
        cursors.clear()
    }

    suspend fun stopAndJoin() {
        stopped = true
        observeJob.cancel()
        val active = workers.values.toList()
        workers.clear()
        for (h in active) {
            h.stopAndJoin()
        }
        cursors.clear()
    }

    private fun updateStatus(
        handle: AccountWorkerHandle,
        state: ImapWorkerState,
        mode: String = "",
        lastError: String = "",
        markSynced: Boolean = false,
    ) {
        val accountId = handle.account.id
        _statuses.update { currentMap ->
            if (workers[accountId] !== handle || stopped) {
                return@update currentMap
            }
            val prev = currentMap[accountId]
            val next = LocalImapAccountStatus(
                accountId = accountId,
                state = state,
                mode = mode,
                lastError = lastError,
                lastSyncWallMs = if (markSynced) clock.currentWallTimeMs() else prev?.lastSyncWallMs,
            )
            currentMap + (accountId to next)
        }
    }

    private fun cursorFor(account: LocalImapAccountConfig, mailbox: String): ImapCursorState {
        val key = CursorKey(
            accountId = account.id,
            imapHost = account.imapHost.lowercase(),
            email = account.email.lowercase(),
            mailbox = mailbox.lowercase(),
        )
        return cursors.computeIfAbsent(key) { ImapCursorState(tuning.maxSeenUidsPerMailbox) }
    }

    private inner class AccountWorkerHandle(
        val account: LocalImapAccountConfig,
    ) {
        private val workerScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.IO)
        private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
        private val markReadQueue = Channel<LocalImapMailRef>(capacity = 32)
        private val activeClient = AtomicReference<DirectImapClient?>(null)
        private val manualRetryRequested = AtomicBoolean(false)
        private val networkResetRequested = AtomicBoolean(false)
        @Volatile
        private var sessionReadyElapsedMs: Long = 0L
        @Volatile
        private var onSessionHealthyCallback: (() -> Unit)? = null

        private var job: Job? = null

        fun start() {
            job = workerScope.launch {
                runSupervisorLoop()
            }
        }

        fun triggerManualCheck() {
            manualRetryRequested.set(true)
            wakeSignal.trySend(Unit)
        }

        fun resetSocketForNetworkChange() {
            networkResetRequested.set(true)
            activeClient.get()?.closeQuietly()
            wakeSignal.trySend(Unit)
        }

        fun enqueueMarkRead(ref: LocalImapMailRef): Boolean {
            val sent = markReadQueue.trySend(ref).isSuccess
            if (sent) {
                wakeSignal.trySend(Unit)
            }
            return sent
        }

        fun stopNow() {
            activeClient.get()?.closeQuietly()
            wakeSignal.close()
            markReadQueue.close()
            job?.cancel()
        }

        suspend fun stopAndJoin() {
            stopNow()
            runCatching { job?.join() }
        }

        private suspend fun runSupervisorLoop() {
            var backoffMs = tuning.initialBackoffMs
            var silentReconnectInProgress = false
            var consecutiveSilentReconnects = 0

            while (workerScope.isActive && !stopped) {
                val graceLock = Any()
                var graceActive = silentReconnectInProgress
                var graceJob: Job? = null
                if (!silentReconnectInProgress) {
                    updateStatus(this, ImapWorkerState.CONNECTING)
                } else if (tuning.silentReconnectGraceMs > 0L) {
                    graceJob = workerScope.launch {
                        delay(tuning.silentReconnectGraceMs)
                        val shouldFlip = synchronized(graceLock) {
                            if (graceActive && workerScope.isActive && !stopped) {
                                graceActive = false
                                true
                            } else {
                                false
                            }
                        }
                        if (shouldFlip) {
                            updateStatus(this@AccountWorkerHandle, ImapWorkerState.CONNECTING)
                        }
                    }
                }
                val stopGrace: () -> Unit = {
                    val toCancel = synchronized(graceLock) {
                        graceActive = false
                        val j = graceJob
                        graceJob = null
                        j
                    }
                    toCancel?.cancel()
                }

                sessionReadyElapsedMs = 0L
                onSessionHealthyCallback = stopGrace
                val outcome = runSingleSession()
                stopGrace()
                onSessionHealthyCallback = null
                if (!workerScope.isActive || stopped) return

                val readyAt = sessionReadyElapsedMs
                val wasEstablished = readyAt > 0L
                val healthyDurMs = if (wasEstablished) {
                    (clock.elapsedRealtimeMs() - readyAt).coerceAtLeast(0L)
                } else {
                    0L
                }

                if (outcome.isAuthError) {
                    silentReconnectInProgress = false
                    consecutiveSilentReconnects = 0
                    backoffMs = tuning.initialBackoffMs
                    updateStatus(
                        handle = this,
                        state = ImapWorkerState.AUTH_ERROR,
                        lastError = outcome.errorMessage,
                    )
                    // Halt reconnect loop until account is edited (restarts worker) or user calls checkNow().
                    manualRetryRequested.set(false)
                    while (workerScope.isActive && !stopped && !manualRetryRequested.getAndSet(false)) {
                        val rec = wakeSignal.receiveCatching()
                        if (rec.isClosed) return
                    }
                    continue
                }

                // Reset exponential backoff and silent-reconnect budget after a healthy session,
                // so routine server/mobile-NAT idle EOFs never accumulate into 60s stalls.
                if (wasEstablished && healthyDurMs >= tuning.healthySessionThresholdMs) {
                    backoffMs = tuning.initialBackoffMs
                    consecutiveSilentReconnects = 0
                }

                if (networkResetRequested.getAndSet(false) || manualRetryRequested.getAndSet(false)) {
                    // Network switched or manual check triggered -> reconnect promptly with reset backoff.
                    silentReconnectInProgress = false
                    backoffMs = tuning.initialBackoffMs
                    continue
                }

                // One-shot silent fast reconnect on routine transient idle disconnect (EOF / BYE / reset).
                if (wasEstablished && outcome.isTransientDisconnect && consecutiveSilentReconnects == 0) {
                    consecutiveSilentReconnects++
                    silentReconnectInProgress = true
                    val jitter = if (tuning.silentReconnectJitterMaxMs > 0L) {
                        Random.nextLong(tuning.silentReconnectJitterMaxMs)
                    } else {
                        0L
                    }
                    val silentWaitMs = (tuning.silentReconnectDelayMs + jitter).coerceAtLeast(1L)
                    waitBackoffOrWake(silentWaitMs)
                    continue
                }

                silentReconnectInProgress = false
                updateStatus(
                    handle = this,
                    state = ImapWorkerState.RECONNECTING,
                    lastError = outcome.errorMessage,
                )

                val jitter = if (tuning.backoffJitterMaxMs > 0L) {
                    Random.nextLong(tuning.backoffJitterMaxMs)
                } else {
                    0L
                }
                val waitMs = backoffMs + jitter
                backoffMs = (backoffMs * 2L).coerceAtMost(tuning.maxBackoffMs)

                val wokeEarly = waitBackoffOrWake(waitMs)
                if (wokeEarly) {
                    backoffMs = tuning.initialBackoffMs
                }
            }
        }

        private fun markSessionHealthy() {
            if (sessionReadyElapsedMs == 0L) {
                sessionReadyElapsedMs = clock.elapsedRealtimeMs().coerceAtLeast(1L)
            }
            onSessionHealthyCallback?.invoke()
        }

        private suspend fun waitBackoffOrWake(waitMs: Long): Boolean {
            return try {
                withTimeout(waitMs) {
                    val rec = wakeSignal.receiveCatching()
                    !rec.isClosed
                }
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                false
            }
        }

        private inner class SessionOutcome(
            val isAuthError: Boolean = false,
            val isTransientDisconnect: Boolean = false,
            val errorMessage: String = "",
        )

        private suspend fun runSingleSession(): SessionOutcome {
            val primaryMailbox = account.mailbox.trim().ifEmpty { "INBOX" }
            val primaryCursor = cursorFor(account, primaryMailbox)
            val wantReadOnly = !account.markReadOnCopy
            val preferSelect = ImapProviderPresets.preferSelectForPush(account.provider, account.imapHost)
            val openReadOnly = wantReadOnly && !preferSelect
            var primarySnapshotInit = false
            var primaryLastUidValidity = 0L
            var primaryLastUidNext = 0L
            var primaryLastMessages = 0
            var spamMailbox: String? = null
            var spamCursor: ImapCursorState? = null
            var spamStatusInit = false
            var spamLastUidValidity = 0L
            var spamLastUidNext = 0L
            var spamLastMessages = 0
            var lastSpamCheckElapsedMs = clock.elapsedRealtimeMs()

            var client: DirectImapClient? = null
            try {
                val latestAccount = accountStore.getAccount(account.id)
                if (latestAccount == null || latestAccount.version != account.version || !latestAccount.enabled) {
                    return SessionOutcome()
                }
                // Exact handshake sequence:
                // 1. Wait for server `* OK` greeting BEFORE authenticating.
                // 2. LOGIN (with synchronizing literals) or AUTHENTICATE XOAUTH2 (reading fresh tokens from store).
                client = connectAndAuthenticate(
                    config = latestAccount,
                    persistOAuthRefresh = true,
                    onClientOpened = { opened -> activeClient.set(opened) },
                )
                // 3. Post-auth CAPABILITY query.
                client.refreshCapabilities()
                // 4. Optional RFC 2971 ID before SELECT/EXAMINE (mandatory on 163/126/yeah.net).
                if (ImapProviderPresets.shouldSendImapId(account.imapHost, account.sendImapId)) {
                    client.sendImapId()
                }
                // 5. Open mailbox: SELECT if markReadOnCopy == true or provider suppresses push on EXAMINE (QQ),
                //    while keeping logical `primaryReadOnly = wantReadOnly || sel.readOnly` so `\Seen` is never modified when off.
                val sel = client.selectMailbox(primaryMailbox, readOnly = openReadOnly)
                var primaryReadOnly = wantReadOnly || sel.readOnly

                // Initial sync (bounded 2-minute / 5-message startup catchup if cursor not yet initialized).
                syncMailbox(
                    client = client,
                    sel = sel,
                    mailbox = primaryMailbox,
                    cursor = primaryCursor,
                    isSpam = false,
                    isStartup = !primaryCursor.initialized,
                    inlineBodyOnExists = false,
                )
                primarySnapshotInit = true
                primaryLastUidValidity = sel.uidValidity
                primaryLastUidNext = sel.uidNext
                primaryLastMessages = sel.numMessages

                // Optional single-connection spam folder discovery & initial catchup.
                if (account.monitorSpam) {
                    spamMailbox = client.discoverSpamMailbox(primaryMailbox)
                    if (spamMailbox != null) {
                        spamCursor = cursorFor(account, spamMailbox)
                        val spSel = client.selectMailbox(spamMailbox, readOnly = openReadOnly)
                        syncMailbox(
                            client = client,
                            sel = spSel,
                            mailbox = spamMailbox,
                            cursor = spamCursor,
                            isSpam = true,
                            isStartup = !spamCursor.initialized,
                            inlineBodyOnExists = false,
                        )
                        spamStatusInit = true
                        spamLastUidValidity = spSel.uidValidity
                        spamLastUidNext = spSel.uidNext
                        spamLastMessages = spSel.numMessages
                        lastSpamCheckElapsedMs = clock.elapsedRealtimeMs()

                        // Always restore primary INBOX cleanly before entering IDLE/polling!
                        primaryReadOnly = restorePrimaryMailboxAndSyncIfChanged(
                            client = client,
                            primaryMailbox = primaryMailbox,
                            primaryCursor = primaryCursor,
                            wantReadOnly = wantReadOnly,
                            openReadOnly = openReadOnly,
                        )
                        primarySnapshotInit = false
                    }
                }

                // Drain any pending mark-read requests safely before entering IDLE/poll loop.
                primaryReadOnly = drainMarkReadQueue(
                    client = client,
                    primaryMailbox = primaryMailbox,
                    primaryCursor = primaryCursor,
                    primaryReadOnly = primaryReadOnly,
                    wantReadOnly = wantReadOnly,
                    openReadOnly = openReadOnly,
                    spamMailbox = spamMailbox,
                    spamCursor = spamCursor,
                )

                // Helper to run optional single-connection spam check between IDLE renewals or poll ticks.
                fun maybeCheckSpamOnSingleConnection(force: Boolean) {
                    val targetSpam = spamMailbox ?: return
                    val targetCursor = spamCursor ?: return
                    if (!account.monitorSpam) return
                    val nowEl = clock.elapsedRealtimeMs()
                    val timerGraceMs = minOf(250L, tuning.spamCheckIntervalMs / 4L)
                    if (!force && nowEl - lastSpamCheckElapsedMs + timerGraceMs < tuning.spamCheckIntervalMs) {
                        return
                    }
                    lastSpamCheckElapsedMs = nowEl

                    if (!force && spamStatusInit && targetCursor.initialized) {
                        val st = client.statusMailbox(targetSpam)
                        if (st != null &&
                            st.uidValidity == spamLastUidValidity &&
                            st.uidNext == spamLastUidNext &&
                            st.numMessages == spamLastMessages
                        ) {
                            return
                        }
                    }

                    val spSel = try {
                        client.selectMailbox(targetSpam, readOnly = openReadOnly)
                    } catch (_: ImapCommandException) {
                        spamStatusInit = false
                        primaryReadOnly = restorePrimaryMailboxAndSyncIfChanged(
                            client = client,
                            primaryMailbox = primaryMailbox,
                            primaryCursor = primaryCursor,
                            wantReadOnly = wantReadOnly,
                            openReadOnly = openReadOnly,
                        )
                        primarySnapshotInit = false
                        return
                    }

                    syncMailbox(
                        client = client,
                        sel = spSel,
                        mailbox = targetSpam,
                        cursor = targetCursor,
                        isSpam = true,
                        isStartup = !targetCursor.initialized,
                        inlineBodyOnExists = false,
                    )
                    spamStatusInit = true
                    spamLastUidValidity = spSel.uidValidity
                    spamLastUidNext = spSel.uidNext
                    spamLastMessages = spSel.numMessages

                    primaryReadOnly = restorePrimaryMailboxAndSyncIfChanged(
                        client = client,
                        primaryMailbox = primaryMailbox,
                        primaryCursor = primaryCursor,
                        wantReadOnly = wantReadOnly,
                        openReadOnly = openReadOnly,
                    )
                    primarySnapshotInit = false
                }

                if (client.supportsIdle) {
                    markSessionHealthy()
                    updateStatus(this, ImapWorkerState.IDLE, mode = "idle", markSynced = true)
                    while (workerScope.isActive && !stopped) {
                        primaryReadOnly = drainMarkReadQueue(
                            client = client,
                            primaryMailbox = primaryMailbox,
                            primaryCursor = primaryCursor,
                            primaryReadOnly = primaryReadOnly,
                            wantReadOnly = wantReadOnly,
                            openReadOnly = openReadOnly,
                            spamMailbox = spamMailbox,
                            spamCursor = spamCursor,
                        )

                        if (client.consumeUnilateralExists()) {
                            syncIncrementalSelected(
                                client = client,
                                mailbox = primaryMailbox,
                                cursor = primaryCursor,
                                isSpam = false,
                                inlineBodyOnExists = true,
                                openReadOnly = openReadOnly,
                            )
                            primarySnapshotInit = false
                            continue
                        }

                        var effectiveIdleTimeoutMs = tuning.idleSegmentTimeoutMs
                        if (spamMailbox != null && account.monitorSpam && tuning.spamCheckIntervalMs > 0L) {
                            effectiveIdleTimeoutMs = minOf(effectiveIdleTimeoutMs, tuning.spamCheckIntervalMs)
                        }
                        if (preferSelect && tuning.unreliableIdleRefreshIntervalMs > 0L) {
                            effectiveIdleTimeoutMs = minOf(effectiveIdleTimeoutMs, tuning.unreliableIdleRefreshIntervalMs)
                        }

                        val idleRes = client.enterIdle(
                            idleSegmentTimeoutMs = effectiveIdleTimeoutMs,
                            doneTimeoutMs = tuning.idleDoneTimeoutMs,
                            wakeSignal = wakeSignal,
                            scope = workerScope,
                        )

                        val drainedCount = drainMarkReadQueueWithCount(
                            client = client,
                            primaryMailbox = primaryMailbox,
                            primaryCursor = primaryCursor,
                            primaryReadOnly = primaryReadOnly,
                            wantReadOnly = wantReadOnly,
                            openReadOnly = openReadOnly,
                            spamMailbox = spamMailbox,
                            spamCursor = spamCursor,
                        ) { newPrimaryRo -> primaryReadOnly = newPrimaryRo }

                        val sawExists = idleRes.sawExists || client.consumeUnilateralExists()
                        val manual = manualRetryRequested.getAndSet(false)

                        // If woken solely to mark a copied OTP read (no EXISTS, no manual check, no timer renewal),
                        // return immediately to IDLE!
                        if (idleRes.wokeBySignal && drainedCount > 0 && !sawExists && !manual && !idleRes.wokeByTimeout) {
                            continue
                        }

                        if (sawExists) {
                            // Fast path: server pushed `* N EXISTS` -> 1-RTT incremental fetch with inline BODY.PEEK[].
                            syncIncrementalSelected(
                                client = client,
                                mailbox = primaryMailbox,
                                cursor = primaryCursor,
                                isSpam = false,
                                inlineBodyOnExists = !idleRes.wokeByTimeout,
                                openReadOnly = openReadOnly,
                            )
                            primarySnapshotInit = false
                        } else if (manual || preferSelect) {
                            // Re-SELECT refreshes server-side mailbox snapshot even on servers that do not push EXISTS
                            // or keep stale selected views across IDLE/NOOP.
                            val reSel = client.selectMailbox(primaryMailbox, readOnly = openReadOnly)
                            primaryReadOnly = wantReadOnly || reSel.readOnly
                            val unchanged = !manual &&
                                primarySnapshotInit &&
                                primaryCursor.initialized &&
                                reSel.uidValidity > 0L &&
                                reSel.uidValidity == primaryCursor.uidValidity &&
                                reSel.uidValidity == primaryLastUidValidity &&
                                reSel.uidNext > 0L &&
                                reSel.uidNext == primaryLastUidNext &&
                                reSel.numMessages == primaryLastMessages &&
                                reSel.uidNext <= primaryCursor.lastProcessedUid + 1L
                            if (unchanged) {
                                markSyncedStatus()
                            } else {
                                syncMailbox(
                                    client = client,
                                    sel = reSel,
                                    mailbox = primaryMailbox,
                                    cursor = primaryCursor,
                                    isSpam = false,
                                    isStartup = !primaryCursor.initialized,
                                    inlineBodyOnExists = false,
                                )
                                primarySnapshotInit = true
                                primaryLastUidValidity = reSel.uidValidity
                                primaryLastUidNext = reSel.uidNext
                                primaryLastMessages = reSel.numMessages
                            }
                        } else {
                            // Standard IDLE renewal: flush pending untagged state via NOOP then fetch metadata only.
                            client.noop()
                            syncIncrementalSelected(
                                client = client,
                                mailbox = primaryMailbox,
                                cursor = primaryCursor,
                                isSpam = false,
                                inlineBodyOnExists = false,
                                openReadOnly = openReadOnly,
                            )
                            primarySnapshotInit = false
                        }

                        if (idleRes.wokeByTimeout || manual) {
                            maybeCheckSpamOnSingleConnection(force = manual)
                        }
                    }
                } else {
                    markSessionHealthy()
                    updateStatus(this, ImapWorkerState.POLLING, mode = "polling", markSynced = true)
                    while (workerScope.isActive && !stopped) {
                        primaryReadOnly = drainMarkReadQueue(
                            client = client,
                            primaryMailbox = primaryMailbox,
                            primaryCursor = primaryCursor,
                            primaryReadOnly = primaryReadOnly,
                            wantReadOnly = wantReadOnly,
                            openReadOnly = openReadOnly,
                            spamMailbox = spamMailbox,
                            spamCursor = spamCursor,
                        )

                        val wokeEarly = waitBackoffOrWake(tuning.pollFallbackIntervalMs)
                        if (!workerScope.isActive || stopped) break

                        val drainedCount = drainMarkReadQueueWithCount(
                            client = client,
                            primaryMailbox = primaryMailbox,
                            primaryCursor = primaryCursor,
                            primaryReadOnly = primaryReadOnly,
                            wantReadOnly = wantReadOnly,
                            openReadOnly = openReadOnly,
                            spamMailbox = spamMailbox,
                            spamCursor = spamCursor,
                        ) { newPrimaryRo -> primaryReadOnly = newPrimaryRo }

                        val manual = manualRetryRequested.getAndSet(false)
                        if (wokeEarly && drainedCount > 0 && !manual) {
                            continue
                        }

                        val noopSawExists = client.noop()
                        val pollSel = client.selectMailbox(primaryMailbox, readOnly = openReadOnly)
                        primaryReadOnly = wantReadOnly || pollSel.readOnly
                        syncMailbox(
                            client = client,
                            sel = pollSel,
                            mailbox = primaryMailbox,
                            cursor = primaryCursor,
                            isSpam = false,
                            isStartup = !primaryCursor.initialized,
                            inlineBodyOnExists = noopSawExists && primaryCursor.initialized && pollSel.uidValidity == primaryCursor.uidValidity,
                        )
                        maybeCheckSpamOnSingleConnection(force = manual)
                    }
                }

                return SessionOutcome()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ImapAuthException) {
                return SessionOutcome(
                    isAuthError = true,
                    errorMessage = e.message ?: "邮箱认证失败",
                )
            } catch (e: Exception) {
                return SessionOutcome(
                    isAuthError = false,
                    isTransientDisconnect = isTransientIdleDisconnect(e),
                    errorMessage = formatDisconnectError(e),
                )
            } finally {
                activeClient.compareAndSet(client, null)
                client?.closeQuietly()
            }
        }

        private fun syncIncrementalSelected(
            client: DirectImapClient,
            mailbox: String,
            cursor: ImapCursorState,
            isSpam: Boolean,
            inlineBodyOnExists: Boolean,
            openReadOnly: Boolean = !account.markReadOnCopy,
        ) {
            if (!cursor.initialized || cursor.uidValidity <= 0L) {
                val sel = client.selectMailbox(mailbox, readOnly = openReadOnly)
                syncMailbox(
                    client = client,
                    sel = sel,
                    mailbox = mailbox,
                    cursor = cursor,
                    isSpam = isSpam,
                    isStartup = true,
                    inlineBodyOnExists = false,
                )
                return
            }
            val syntheticSel = ImapSelectResult(
                mailbox = mailbox,
                numMessages = 1,
                uidValidity = cursor.uidValidity,
                uidNext = cursor.lastProcessedUid + 1L,
                readOnly = !account.markReadOnCopy,
            )
            syncMailbox(
                client = client,
                sel = syntheticSel,
                mailbox = mailbox,
                cursor = cursor,
                isSpam = isSpam,
                isStartup = false,
                inlineBodyOnExists = inlineBodyOnExists,
            )
        }

        private fun syncMailbox(
            client: DirectImapClient,
            sel: ImapSelectResult,
            mailbox: String,
            cursor: ImapCursorState,
            isSpam: Boolean,
            isStartup: Boolean,
            inlineBodyOnExists: Boolean,
        ) {
            var effectiveStartup = isStartup
            var effectiveInline = inlineBodyOnExists

            // UIDVALIDITY change invalidates all previous UID watermarks!
            if (sel.uidValidity > 0L && cursor.uidValidity != sel.uidValidity) {
                cursor.reset(sel.uidValidity)
                effectiveStartup = true
                effectiveInline = false
            }

            if (sel.numMessages <= 0) {
                cursor.initialized = true
                if (!isSpam) {
                    markSyncedStatus()
                }
                return
            }

            val messages = if (effectiveStartup || !cursor.initialized) {
                val startSeq = (sel.numMessages - tuning.startupCatchupMaxMsgs + 1).coerceAtLeast(1)
                client.fetchSeqMetadata(startSeq, sel.numMessages)
            } else {
                client.fetchUidRange(
                    startUid = cursor.lastProcessedUid + 1L,
                    includeInlineBody = effectiveInline,
                    inlineBodyMaxBytes = tuning.inlineBodyMaxBytes,
                )
            }

            val nowWallMs = clock.currentWallTimeMs()
            val catchupWindowMs = if (effectiveStartup) {
                tuning.startupCatchupWindowMs
            } else {
                OtpExtractor.MAX_PARSED_TTL_SECONDS * 1_000L
            }

            val fresh = ArrayList<ImapFetchedMessage>()
            for (msg in messages) {
                if (msg.uid <= 0L) continue
                // RFC 3501 `(lastUid+1):*` tail-repeat guard: NEVER re-process old/seen UIDs!
                if (cursor.isSeen(msg.uid)) continue
                if (!effectiveStartup && msg.uid <= cursor.lastProcessedUid) continue

                val msgDate = msg.internalDateWallMs
                if (msgDate != null && nowWallMs - msgDate > catchupWindowMs) {
                    cursor.markSeen(msg.uid)
                    continue
                }
                fresh.add(msg)
            }

            for (msg in fresh) {
                if (!workerScope.isActive || stopped) break
                val inlineRaw = msg.rawBody
                if (inlineRaw != null && inlineRaw.isNotEmpty()) {
                    val found = parseAndEmitEmail(
                        mailbox = mailbox,
                        uidValidity = cursor.uidValidity,
                        isSpam = isSpam,
                        uid = msg.uid,
                        internalDateWallMs = msg.internalDateWallMs,
                        rawBody = inlineRaw,
                    )
                    if (!found && msg.rfc822Size > tuning.inlineBodyMaxBytes.toLong()) {
                        val largerRaw = client.fetchMessageBody(msg.uid, partialMaxBytes = tuning.fallbackBodyMaxBytes)
                        if (largerRaw != null && largerRaw.isNotEmpty()) {
                            parseAndEmitEmail(
                                mailbox = mailbox,
                                uidValidity = cursor.uidValidity,
                                isSpam = isSpam,
                                uid = msg.uid,
                                internalDateWallMs = msg.internalDateWallMs,
                                rawBody = largerRaw,
                            )
                        }
                    }
                    cursor.markSeen(msg.uid)
                    continue
                }

                val bodyBytes = client.fetchMessageBody(msg.uid, partialMaxBytes = tuning.inlineBodyMaxBytes)
                if (bodyBytes != null && bodyBytes.isNotEmpty()) {
                    val found = parseAndEmitEmail(
                        mailbox = mailbox,
                        uidValidity = cursor.uidValidity,
                        isSpam = isSpam,
                        uid = msg.uid,
                        internalDateWallMs = msg.internalDateWallMs,
                        rawBody = bodyBytes,
                    )
                    if (!found && msg.rfc822Size > tuning.inlineBodyMaxBytes.toLong()) {
                        val largerRaw = client.fetchMessageBody(msg.uid, partialMaxBytes = tuning.fallbackBodyMaxBytes)
                        if (largerRaw != null && largerRaw.isNotEmpty()) {
                            parseAndEmitEmail(
                                mailbox = mailbox,
                                uidValidity = cursor.uidValidity,
                                isSpam = isSpam,
                                uid = msg.uid,
                                internalDateWallMs = msg.internalDateWallMs,
                                rawBody = largerRaw,
                            )
                        }
                    }
                }
                cursor.markSeen(msg.uid)
            }

            cursor.initialized = true
            if (!isSpam) {
                markSyncedStatus()
            }
        }

        private fun parseAndEmitEmail(
            mailbox: String,
            uidValidity: Long,
            isSpam: Boolean,
            uid: Long,
            internalDateWallMs: Long?,
            rawBody: ByteArray,
        ): Boolean {
            val parsed = MimeEmailParser.parse(rawBody)
            val extracted = OtpExtractor.extractEmail(
                sender = parsed.fromAddress,
                senderName = parsed.fromName,
                subject = parsed.subject,
                textBody = parsed.textBody,
                htmlBody = parsed.htmlBody,
            )
            if (!extracted.found) return false

            val nowWallMs = clock.currentWallTimeMs()
            val nowElapsedMs = clock.elapsedRealtimeMs()
            val totalTtlSec = (extracted.ttlSeconds ?: tuning.defaultOtpTtlSeconds)
                .coerceIn(OtpExtractor.MIN_PARSED_TTL_SECONDS, OtpExtractor.MAX_PARSED_TTL_SECONDS)
            val ageSec = if (internalDateWallMs != null && nowWallMs > internalDateWallMs) {
                ((nowWallMs - internalDateWallMs) / 1_000L).toInt().coerceAtLeast(0)
            } else {
                0
            }
            val remainingSec = totalTtlSec - ageSec
            if (remainingSec <= 0) {
                return false
            }

            val baseLabel = account.name.trim().ifEmpty { account.email.trim() }
            val sourceLabel = if (isSpam) "$baseLabel · 垃圾箱" else baseLabel
            val receivedWall = if (internalDateWallMs != null && internalDateWallMs <= nowWallMs) {
                internalDateWallMs
            } else {
                nowWallMs
            }
            val remainingMs = remainingSec * 1_000L

            val otp = IncomingOtp(
                id = "imap:${account.id}:$mailbox:$uidValidity:$uid",
                code = extracted.code,
                channel = "email",
                issuer = extracted.issuer,
                sourceLabel = sourceLabel,
                sender = parsed.fromAddress,
                snippet = extracted.snippet,
                simulated = false,
                fromSpam = isSpam,
                sourceDeviceId = "",
                source = IncomingOtpSource.LOCAL_IMAP,
                receivedAtWallMs = receivedWall,
                expiresAtWallMs = nowWallMs + remainingMs,
                expiresAtElapsedMs = nowElapsedMs + remainingMs,
                localImapRef = LocalImapMailRef(
                    accountId = account.id,
                    accountVersion = account.version,
                    mailbox = mailbox,
                    uidValidity = uidValidity,
                    uid = uid,
                    autoMarkEligible = extracted.autoMarkEligible,
                ),
            )
            onOtpExtracted(otp)
            return true
        }

        private fun drainMarkReadQueue(
            client: DirectImapClient,
            primaryMailbox: String,
            primaryCursor: ImapCursorState,
            primaryReadOnly: Boolean,
            wantReadOnly: Boolean,
            openReadOnly: Boolean,
            spamMailbox: String?,
            spamCursor: ImapCursorState?,
        ): Boolean {
            var latestRo = primaryReadOnly
            drainMarkReadQueueWithCount(
                client = client,
                primaryMailbox = primaryMailbox,
                primaryCursor = primaryCursor,
                primaryReadOnly = primaryReadOnly,
                wantReadOnly = wantReadOnly,
                openReadOnly = openReadOnly,
                spamMailbox = spamMailbox,
                spamCursor = spamCursor,
            ) { latestRo = it }
            return latestRo
        }

        private fun drainMarkReadQueueWithCount(
            client: DirectImapClient,
            primaryMailbox: String,
            primaryCursor: ImapCursorState,
            primaryReadOnly: Boolean,
            wantReadOnly: Boolean,
            openReadOnly: Boolean,
            spamMailbox: String?,
            spamCursor: ImapCursorState?,
            onPrimaryReadOnlyUpdated: (Boolean) -> Unit,
        ): Int {
            var currentPrimaryRo = primaryReadOnly
            var executed = 0
            while (true) {
                val ref = markReadQueue.tryReceive().getOrNull() ?: break
                // 4-way safety guard:
                // 1. accountId & accountVersion exact match
                // 2. autoMarkEligible && account.markReadOnCopy
                // 3. mailbox match (case-insensitive)
                // 4. uidValidity exact match AND !selectedReadOnly
                if (ref.accountId != account.id || ref.accountVersion != account.version) continue
                if (!ref.autoMarkEligible || !account.markReadOnCopy) continue
                if (ref.uid <= 0L || ref.uidValidity <= 0L) continue

                if (ref.mailbox.equals(primaryMailbox, ignoreCase = true)) {
                    if (!currentPrimaryRo &&
                        primaryCursor.uidValidity > 0L &&
                        ref.uidValidity == primaryCursor.uidValidity
                    ) {
                        try {
                            client.uidStoreSeen(ref.uid)
                            executed++
                        } catch (_: ImapCommandException) {
                            // Ignore non-fatal server NO/BAD; let IOException trigger clean reconnect.
                        }
                    }
                } else if (spamMailbox != null &&
                    spamCursor != null &&
                    ref.mailbox.equals(spamMailbox, ignoreCase = true) &&
                    spamCursor.uidValidity > 0L &&
                    ref.uidValidity == spamCursor.uidValidity
                ) {
                    val spSel = try {
                        client.selectMailbox(spamMailbox, readOnly = false)
                    } catch (_: ImapCommandException) {
                        null
                    }
                    if (spSel != null && !spSel.readOnly && spSel.uidValidity == ref.uidValidity) {
                        try {
                            client.uidStoreSeen(ref.uid)
                            executed++
                        } catch (_: ImapCommandException) {
                        }
                    }
                    currentPrimaryRo = restorePrimaryMailboxAndSyncIfChanged(
                        client = client,
                        primaryMailbox = primaryMailbox,
                        primaryCursor = primaryCursor,
                        wantReadOnly = wantReadOnly,
                        openReadOnly = openReadOnly,
                    )
                    onPrimaryReadOnlyUpdated(currentPrimaryRo)
                }
            }
            return executed
        }

        private fun restorePrimaryMailboxAndSyncIfChanged(
            client: DirectImapClient,
            primaryMailbox: String,
            primaryCursor: ImapCursorState,
            wantReadOnly: Boolean,
            openReadOnly: Boolean,
        ): Boolean {
            val restored = client.selectMailbox(primaryMailbox, readOnly = openReadOnly)
            val effectiveReadOnly = wantReadOnly || restored.readOnly
            val uidValidityChanged = restored.uidValidity > 0L && primaryCursor.uidValidity != restored.uidValidity
            val hasPotentialNewMsgs = restored.numMessages > 0 &&
                (restored.uidNext == 0L || restored.uidNext > primaryCursor.lastProcessedUid + 1L)
            if (uidValidityChanged || hasPotentialNewMsgs) {
                syncMailbox(
                    client = client,
                    sel = restored,
                    mailbox = primaryMailbox,
                    cursor = primaryCursor,
                    isSpam = false,
                    isStartup = !primaryCursor.initialized,
                    inlineBodyOnExists = false,
                )
            }
            return effectiveReadOnly
        }

        private fun markSyncedStatus() {
            val accountId = account.id
            _statuses.update { currentMap ->
                if (workers[accountId] !== this || stopped) {
                    return@update currentMap
                }
                val cur = currentMap[accountId]
                val next = LocalImapAccountStatus(
                    accountId = accountId,
                    state = cur?.state ?: ImapWorkerState.CONNECTING,
                    mode = cur?.mode.orEmpty(),
                    lastError = "",
                    lastSyncWallMs = clock.currentWallTimeMs(),
                )
                currentMap + (accountId to next)
            }
        }
    }

    companion object {
        internal const val OAUTH_REFRESH_SKEW_MS = 120_000L

        internal fun isTransientIdleDisconnect(err: Throwable): Boolean {
            if (err is ImapCommandException) return false
            if (err is ImapDisconnectedException || err is java.io.EOFException) return true
            val low = err.message?.lowercase().orEmpty()
            return low.contains("eof") ||
                low.contains("connection reset") ||
                low.contains("broken pipe") ||
                low.contains("software caused connection abort") ||
                low.contains("socket closed") ||
                low.contains("bye")
        }

        internal fun formatDisconnectError(err: Throwable): String {
            val raw = err.message?.trim().orEmpty()
            val low = raw.lowercase()
            return when {
                err is java.io.EOFException || low.contains("eof") ->
                    "长连接被服务器或网络断开 (EOF), 正在自动重连"
                low.contains("connection reset") || low.contains("broken pipe") || low.contains("connection abort") ->
                    "网络连接被重置, 正在自动重连"
                low.contains("timed out") || low.contains("timeout") ->
                    "连接或响应超时, 正在自动重连"
                else -> raw.take(120)
            }
        }
    }
}
