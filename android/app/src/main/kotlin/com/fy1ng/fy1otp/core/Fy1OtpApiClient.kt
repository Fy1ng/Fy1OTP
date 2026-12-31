package com.fy1ng.fy1otp.core

import com.fy1ng.fy1otp.imap.AccountSyncBundle
import com.fy1ng.fy1otp.imap.AccountSyncProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import java.io.IOException
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLException

data class RelayCallTag(
    val epoch: Long,
    val redactionEpoch: Long,
    val redacted: Boolean,
)

private class EpochCancelledException : IOException("relay epoch cancelled")
private class StaleUnredactedSnapshotException : IOException("stale unredacted snapshot blocked")

private class OneShotJsonRequestBody(
    private val bytes: ByteArray,
    private val mediaType: MediaType,
) : RequestBody() {
    @Volatile
    private var consumed = false

    override fun contentType(): MediaType = mediaType
    override fun contentLength(): Long = bytes.size.toLong()
    override fun isOneShot(): Boolean = true

    override fun writeTo(sink: BufferedSink) {
        if (consumed) {
            throw IOException("single-use pairing request body cannot be replayed")
        }
        consumed = true
        sink.write(bytes)
    }
}

@Serializable
data class HealthResponse(
    val service: String = "",
    val status: String = "",
    val version: String = "",
    val authRequired: Boolean = false,
)

@Serializable
private data class InfoResponse(
    val version: String = "",
    val otpTtlSeconds: Int = 300,
)

@Serializable
data class QrPairingPayload(
    val v: Int = 0,
    val endpoints: List<String> = emptyList(),
    val pairingToken: String = "",
    val authRequired: Boolean = false,
)

@Serializable
private data class PairingClaimRequest(
    val pairingToken: String,
    val deviceId: String,
    val deviceName: String,
)

@Serializable
private data class PairingClaimResponse(
    val paired: Boolean = false,
    val serverName: String = "",
    val authRequired: Boolean = false,
    val token: String = "",
    val error: String = "",
)

@Serializable
private data class AccountSyncClaimRequest(
    val syncId: String,
    val claimToken: String,
    val deviceId: String,
    val deviceName: String,
)

@Serializable
private data class AccountSyncClaimResponse(
    val v: Int = 0,
    val syncId: String = "",
    val alg: String = "",
    val nonce: String = "",
    val ciphertext: String = "",
    val error: String = "",
)

@Serializable
data class SmsIngestRequest(
    val messageId: String,
    val deviceId: String,
    val deviceName: String,
    val simSlot: Int,
    val sender: String,
    val body: String,
    val code: String,
    val issuer: String,
    val redacted: Boolean,
    val ageSeconds: Int,
    val ttlSeconds: Int? = null,
    val receivedAt: String,
)

@Serializable
private data class SmsIngestReceipt(
    val accepted: Boolean = false,
    val duplicate: Boolean = false,
    val reason: String = "",
    val seq: Long = 0L,
    val error: String = "",
)

@Serializable
data class DeviceHeartbeatRequest(
    val deviceId: String,
    val deviceName: String,
    val status: String,
)

@Serializable
data class ServerOtpDto(
    val id: String = "",
    val dedupeKey: String = "",
    val code: String = "",
    val channel: String = "",
    val sourceLabel: String = "",
    val sourceDeviceId: String = "",
    val issuer: String = "",
    val domainHints: List<String>? = null,
    val sender: String = "",
    val snippet: String = "",
    val redacted: Boolean = false,
    val simulated: Boolean = false,
    val fromSpam: Boolean = false,
    val receivedAt: String = "",
    val expiresAt: String = "",
    val usedAt: String? = null,
) {
    override fun toString(): String =
        "ServerOtpDto(id=$id, channel=$channel, issuer=$issuer, sourceLabel=$sourceLabel, " +
            "sourceDeviceId=$sourceDeviceId, simulated=$simulated, fromSpam=$fromSpam, used=${usedAt != null})"
}

@Serializable
private data class OtpListResponse(
    val seq: Long = 0L,
    val items: List<ServerOtpDto> = emptyList(),
)

@Serializable
private data class MarkOtpUsedResponse(
    val changed: Boolean = false,
    val seq: Long = 0L,
)

@Serializable
private data class CheckAllAccountsResponse(
    val triggered: Int = 0,
)

data class VerifiedHealth(
    val endpoint: ValidatedEndpoint,
    val version: String,
    val authRequired: Boolean,
    val latencyMs: Long,
)

sealed interface ClaimOutcome {
    data class Success(
        val credentials: PairedServerCredentials,
        val serverVersion: String,
        val latencyMs: Long,
    ) : ClaimOutcome

    data class UncertainTimeout(val message: String) : ClaimOutcome
    data class Rejected(val message: String) : ClaimOutcome
}

sealed interface AccountSyncClaimOutcome {
    data class Success(
        val bundle: AccountSyncBundle,
        val origin: String,
        val latencyMs: Long,
    ) : AccountSyncClaimOutcome

    data class UncertainTimeout(val message: String) : AccountSyncClaimOutcome
    data class Rejected(val message: String) : AccountSyncClaimOutcome
}

sealed interface IngestOutcome {
    data class DeliveredNew(val latencyMs: Long, val seq: Long) : IngestOutcome
    data class Deduplicated(val reason: String) : IngestOutcome
    data class RejectedByBusiness(val reason: String) : IngestOutcome
    data class PermanentHttpError(val httpCode: Int, val message: String) : IngestOutcome
    data class TransientFailure(val message: String) : IngestOutcome
    data object CancelledByLifecycle : IngestOutcome
}

enum class ProbeSpeed {
    STANDARD,
    FAST_PAIRING,
    REACHABILITY_2500MS,
    SUBNET_SCAN,
}

/**
 * Strict, non-redirecting HTTP client for Fy1OTP v1 protocol:
 * - Forces `Proxy.NO_PROXY` for all private LAN, loopback, and Tailscale/CGNAT endpoints so
 *   Android VPN-injected local HTTP proxies (`127.0.0.1:7890`) in Global Mode never hijack LAN traffic.
 * - Binds private LAN sockets to the matching physical Wi-Fi/Ethernet [android.net.Network] when available
 *   (falling back cleanly to unbound `Proxy.NO_PROXY` sockets if VPN kernel rules forbid `bindSocket`).
 * - Atomically gates ALL relay `Call` creations and cancellations under `callGateLock` across every transport variant.
 */
class Fy1OtpApiClient(
    baseClient: OkHttpClient? = null,
    private val networkProvider: LanNetworkProvider = NoOpLanNetworkProvider,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val callGateLock = Any()
    private var minAllowedEpoch: Long = 1L
    private var minRedactionEpoch: Long = 0L
    private val activeRelayCalls = LinkedHashSet<Call>()

    private val defaultPool = ConnectionPool(5, 1, TimeUnit.MINUTES)
    private val directPool = ConnectionPool(5, 1, TimeUnit.MINUTES)

    val httpClient: OkHttpClient = (baseClient ?: OkHttpClient.Builder().connectionPool(defaultPool).build())
        .newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            if (baseClient == null) {
                connectTimeout(2_500, TimeUnit.MILLISECONDS)
                readTimeout(4_000, TimeUnit.MILLISECONDS)
                writeTimeout(4_000, TimeUnit.MILLISECONDS)
                callTimeout(5_000, TimeUnit.MILLISECONDS)
            }
        }
        .build()

    // Dedicated Proxy.NO_PROXY client with isolated ConnectionPool so system/VPN HTTP proxy changes
    // never cross-contaminate direct LAN or Tailscale sockets.
    private val directNoProxyBaseClient: OkHttpClient = httpClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectionPool(directPool)
        .build()

    /**
     * Evicts pooled idle connections whenever Wi-Fi / VPN / cellular network topology changes
     * so subsequent calls immediately bind to the freshly active physical interface.
     */
    fun evictAllConnections() {
        defaultPool.evictAll()
        directPool.evictAll()
        httpClient.connectionPool.evictAll()
    }

    private fun selectTransportClient(
        endpoint: ValidatedEndpoint,
        noRetry: Boolean = false,
        speed: ProbeSpeed = ProbeSpeed.STANDARD,
    ): OkHttpClient {
        // Decouple IP address locality from HTTP/HTTPS scheme: private LAN (RFC1918 / ULA), CGNAT (100.64/10),
        // and loopback targets MUST ALWAYS bypass system HTTP proxies on the very first request even over https://!
        val physicalSf: SocketFactory? = if (endpoint.isPrivateLanHost) {
            networkProvider.selectPhysicalLanSocketFactory(endpoint.host)
        } else {
            null
        }

        val root = if (endpoint.isLocalOrOverlayHost) {
            directNoProxyBaseClient
        } else {
            httpClient
        }

        if (physicalSf == null && !noRetry && speed == ProbeSpeed.STANDARD) {
            return root
        }

        return root.newBuilder().apply {
            if (physicalSf != null) {
                socketFactory(physicalSf)
            }
            if (noRetry || speed != ProbeSpeed.STANDARD) {
                retryOnConnectionFailure(false)
            }
            when (speed) {
                ProbeSpeed.STANDARD -> Unit
                ProbeSpeed.FAST_PAIRING -> {
                    connectTimeout(1_200, TimeUnit.MILLISECONDS)
                    readTimeout(1_500, TimeUnit.MILLISECONDS)
                    callTimeout(1_800, TimeUnit.MILLISECONDS)
                }
                ProbeSpeed.REACHABILITY_2500MS -> {
                    connectTimeout(1_500, TimeUnit.MILLISECONDS)
                    readTimeout(2_000, TimeUnit.MILLISECONDS)
                    callTimeout(2_500, TimeUnit.MILLISECONDS)
                }
                ProbeSpeed.SUBNET_SCAN -> {
                    connectTimeout(380, TimeUnit.MILLISECONDS)
                    readTimeout(450, TimeUnit.MILLISECONDS)
                    callTimeout(580, TimeUnit.MILLISECONDS)
                }
            }
        }.build()
    }

    private fun shouldRetryHttpsWithoutDeadLocalProxy(endpoint: ValidatedEndpoint, err: Throwable): Boolean {
        if (endpoint.kind != EndpointKind.HTTPS || endpoint.isLocalOrOverlayHost) return false
        return err is ConnectException && networkProvider.hasLocalSystemHttpProxy()
    }

    /**
     * Atomically rejects any future calls with `epoch < newMinAllowedEpoch` AND cancels all
     * already-created calls belonging to older epochs (even before OkHttp's execute() registers them).
     */
    fun cancelCallsBeforeEpoch(newMinAllowedEpoch: Long) {
        val toCancel: List<Call>
        synchronized(callGateLock) {
            if (newMinAllowedEpoch > minAllowedEpoch) {
                minAllowedEpoch = newMinAllowedEpoch
            }
            toCancel = activeRelayCalls.filter { call ->
                val tag = call.request().tag(RelayCallTag::class.java)
                tag == null || tag.epoch < minAllowedEpoch
            }
        }
        for (call in toCancel) {
            call.cancel()
        }
    }

    /**
     * Atomically advances `minRedactionEpoch` so any not-yet-registered plaintext snapshot
     * is rejected before entering OkHttp, AND cancels any already-registered unredacted Call.
     */
    fun advanceRedactionEpochAndCancelUnredacted(newMinRedactionEpoch: Long) {
        val toCancel: List<Call> = synchronized(callGateLock) {
            if (newMinRedactionEpoch > minRedactionEpoch) {
                minRedactionEpoch = newMinRedactionEpoch
            }
            activeRelayCalls.filter { call ->
                val tag = call.request().tag(RelayCallTag::class.java)
                tag != null && !tag.redacted
            }
        }
        for (call in toCancel) {
            call.cancel()
        }
    }

    private fun executeEpochGatedCall(client: OkHttpClient, tag: RelayCallTag, request: Request): Response {
        val call: Call = synchronized(callGateLock) {
            if (tag.epoch < minAllowedEpoch) {
                throw EpochCancelledException()
            }
            if (!tag.redacted && tag.redactionEpoch < minRedactionEpoch) {
                throw StaleUnredactedSnapshotException()
            }
            client.newCall(request).also { activeRelayCalls.add(it) }
        }
        try {
            return call.execute()
        } finally {
            synchronized(callGateLock) {
                activeRelayCalls.remove(call)
            }
        }
    }

    suspend fun checkHealth(
        endpoint: ValidatedEndpoint,
        fastProbe: Boolean = false,
        speed: ProbeSpeed = if (fastProbe) ProbeSpeed.FAST_PAIRING else ProbeSpeed.STANDARD,
    ): Result<VerifiedHealth> = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        val req = Request.Builder()
            .url("${endpoint.origin}/api/v1/health")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        val primaryClient = selectTransportClient(endpoint, noRetry = speed != ProbeSpeed.STANDARD, speed = speed)

        fun executeOnce(c: OkHttpClient): Response = c.newCall(req).execute()

        try {
            val response = try {
                executeOnce(primaryClient)
            } catch (e: IOException) {
                if (shouldRetryHttpsWithoutDeadLocalProxy(endpoint, e)) {
                    val directFallback = directNoProxyBaseClient.newBuilder().apply {
                        if (speed != ProbeSpeed.STANDARD) retryOnConnectionFailure(false)
                    }.build()
                    executeOnce(directFallback)
                } else {
                    throw e
                }
            }

            response.use { resp ->
                if (resp.code in 300..399) {
                    return@withContext Result.failure(IllegalStateException("服务端返回了重定向响应, 已按安全策略拦截"))
                }
                if (resp.code == 403) {
                    return@withContext Result.failure(
                        IllegalStateException("服务端拒绝了当前访问主机 (${endpoint.host}), 请检查服务端允许访问的主机列表")
                    )
                }
                if (resp.code != 200) {
                    return@withContext Result.failure(
                        IllegalStateException("未检测到有效的 Fy1OTP 服务接口 (HTTP ${resp.code})")
                    )
                }
                val bodyText = resp.body?.string().orEmpty()
                val parsed = json.decodeFromString(HealthResponse.serializer(), bodyText)
                if (parsed.service != "fy1otp" || parsed.status != "ok") {
                    return@withContext Result.failure(IllegalStateException("目标端口不是运行中的 Fy1OTP 服务"))
                }
                val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                Result.success(
                    VerifiedHealth(
                        endpoint = endpoint,
                        version = parsed.version.ifBlank { "0.1.0" },
                        authRequired = parsed.authRequired,
                        latencyMs = latencyMs,
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException(diagnoseOrHumanizeError(endpoint, e)))
        }
    }

    suspend fun verifyAuthAndFetchTtl(
        endpoint: ValidatedEndpoint,
        bearerToken: String?,
    ): Result<Int> = withContext(Dispatchers.IO) {
        val cleanToken = bearerToken?.trim().orEmpty()
        if (cleanToken.isNotEmpty() && !isValidHttpHeaderToken(cleanToken)) {
            return@withContext Result.failure(
                IllegalArgumentException("访问密钥包含无效字符 (仅支持可见英文字符、数字与符号, 请检查是否误粘了中文或空格)")
            )
        }
        val reqBuilder = Request.Builder()
            .url("${endpoint.origin}/api/v1/info")
            .header("Cache-Control", "no-store")
            .get()
        if (cleanToken.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $cleanToken")
        }
        val req = reqBuilder.build()
        val primaryClient = selectTransportClient(endpoint)

        try {
            val response = try {
                primaryClient.newCall(req).execute()
            } catch (e: IOException) {
                if (shouldRetryHttpsWithoutDeadLocalProxy(endpoint, e)) {
                    directNoProxyBaseClient.newCall(req).execute()
                } else {
                    throw e
                }
            }

            response.use { resp ->
                when (resp.code) {
                    200 -> {
                        val parsed = json.decodeFromString(InfoResponse.serializer(), resp.body?.string().orEmpty())
                        Result.success(parsed.otpTtlSeconds.coerceIn(60, 900))
                    }
                    401 -> Result.failure(IllegalStateException("访问密钥不正确或未填写, 服务端已开启鉴权保护"))
                    403 -> Result.failure(IllegalStateException("服务端拒绝了当前 Host 访问, 请检查允许的主机设置"))
                    in 300..399 -> Result.failure(IllegalStateException("服务端返回重定向, 已按安全策略拒绝"))
                    else -> Result.failure(IllegalStateException("连接校验未通过 (HTTP ${resp.code})"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException(diagnoseOrHumanizeError(endpoint, e)))
        }
    }

    /**
     * Claims a single-use 5-minute QR pairing token against ONE verified reachable endpoint,
     * using a non-replayable OneShotRequestBody (strictly zero application-level or OkHttp retries)
     * and binding the returned token strictly to that single origin.
     */
    suspend fun pairFromQrJson(
        rawQrJson: String,
        deviceId: String,
        deviceName: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): ClaimOutcome = withContext(Dispatchers.IO) {
        val trimmed = rawQrJson.trim()
        if (trimmed.isEmpty()) {
            return@withContext ClaimOutcome.Rejected("配对二维码内容为空")
        }
        if (AccountSyncProtocol.isAccountSyncQrText(trimmed)) {
            return@withContext ClaimOutcome.Rejected("这是邮箱同步码，请在「邮箱监听 -> 从电脑扫码同步」中使用")
        }
        val qr = try {
            json.decodeFromString(QrPairingPayload.serializer(), trimmed)
        } catch (_: Exception) {
            return@withContext ClaimOutcome.Rejected("无法识别此二维码, 请扫描 Fy1OTP 桌面端生成的 5 分钟配对码")
        }
        if (qr.v != 1 || qr.pairingToken.isBlank() || qr.endpoints.isEmpty()) {
            return@withContext ClaimOutcome.Rejected("配对码格式不兼容或缺少服务端地址")
        }

        val validCandidates = mutableListOf<ValidatedEndpoint>()
        var firstPolicyError: String? = null
        for (rawEp in qr.endpoints) {
            when (val res = EndpointPolicy.validate(rawEp)) {
                is EndpointValidationResult.Valid -> {
                    if (validCandidates.none { it.origin == res.endpoint.origin }) {
                        validCandidates.add(res.endpoint)
                    }
                }
                is EndpointValidationResult.Invalid -> {
                    if (firstPolicyError == null) firstPolicyError = res.message
                }
            }
        }
        if (validCandidates.isEmpty()) {
            return@withContext ClaimOutcome.Rejected(
                firstPolicyError ?: "配对码中的服务端地址未通过安全策略校验"
            )
        }

        val reachable = coroutineScope {
            validCandidates.map { candidate ->
                async {
                    checkHealth(candidate, fastProbe = true).getOrNull()
                }
            }.awaitAll().filterNotNull()
        }

        if (reachable.isEmpty()) {
            val firstLanCandidate = validCandidates.firstOrNull { it.kind == EndpointKind.PRIVATE_LAN_HTTP }
            val vpnHint = firstLanCandidate?.let { networkProvider.diagnoseLanReachabilityBlock(it.host) }
            if (vpnHint != null) {
                return@withContext ClaimOutcome.Rejected(vpnHint)
            }
            val joined = validCandidates.joinToString(" / ") { it.origin }
            val onlyLoopback = validCandidates.all { it.kind == EndpointKind.LOOPBACK_HTTP }
            return@withContext if (onlyLoopback) {
                ClaimOutcome.Rejected(
                    "该配对码仅包含电脑本机回环地址 ($joined). 请在电脑端点击「一键开启局域网接入并生成配对码」后重新扫码"
                )
            } else {
                ClaimOutcome.Rejected(
                    "无法连接配对码中的服务端 ($joined). 请确认手机与电脑处于同一局域网, 且电脑端已开启局域网接入并放行防火墙"
                )
            }
        }

        val winner = reachable.minWith(
            compareBy<VerifiedHealth> { EndpointPolicy.rankPreference(it.endpoint.kind) }
                .thenBy { it.latencyMs }
        )

        val claimBytes = json.encodeToString(
            PairingClaimRequest.serializer(),
            PairingClaimRequest(
                pairingToken = qr.pairingToken.trim(),
                deviceId = deviceId,
                deviceName = deviceName,
            )
        ).encodeToByteArray()

        val claimReq = Request.Builder()
            .url("${winner.endpoint.origin}/api/v1/pairing/claim")
            .header("Cache-Control", "no-store")
            .post(OneShotJsonRequestBody(claimBytes, jsonMediaType))
            .build()

        // Strictly single-shot claim client: retryOnConnectionFailure(false) and ZERO app-level replay.
        val singleShotClaimClient = selectTransportClient(winner.endpoint, noRetry = true)

        val startNs = System.nanoTime()
        try {
            singleShotClaimClient.newCall(claimReq).execute().use { resp ->
                val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                if (resp.code in 300..399) {
                    return@withContext ClaimOutcome.Rejected("服务端返回重定向响应, 已按安全策略拦截")
                }
                if (resp.code == 401) {
                    return@withContext ClaimOutcome.Rejected("配对码已过期或已被使用, 请在电脑端点击「刷新 5 分钟配对码」后重新扫码")
                }
                if (resp.code == 403) {
                    return@withContext ClaimOutcome.Rejected("服务端拒绝了当前地址的 Host 校验, 请检查服务端允许访问的主机列表")
                }
                val respText = resp.body?.string().orEmpty()
                if (resp.code != 200) {
                    return@withContext ClaimOutcome.Rejected("配对请求未通过 (HTTP ${resp.code})")
                }
                val claimResp = json.decodeFromString(PairingClaimResponse.serializer(), respText)
                if (!claimResp.paired) {
                    return@withContext ClaimOutcome.Rejected("服务端未确认配对状态, 请刷新二维码重试")
                }
                val token = if (claimResp.authRequired) claimResp.token.trim() else ""
                if (claimResp.authRequired && (token.isBlank() || !isValidHttpHeaderToken(token))) {
                    return@withContext ClaimOutcome.Rejected("服务端已启用鉴权但下发的访问凭据无效, 请重试或手动配置")
                }

                val ttl = verifyAuthAndFetchTtl(winner.endpoint, token).getOrDefault(300)
                ClaimOutcome.Success(
                    credentials = PairedServerCredentials(
                        origin = winner.endpoint.origin,
                        authRequired = claimResp.authRequired,
                        bearerToken = token,
                        serverOtpTtlSeconds = ttl,
                        pairedAtEpochMs = nowEpochMs,
                    ),
                    serverVersion = winner.version,
                    latencyMs = latencyMs,
                )
            }
        } catch (e: IOException) {
            val isTimeout = e is SocketTimeoutException ||
                (e is java.io.InterruptedIOException && e.message?.contains("timeout", ignoreCase = true) == true)
            if (isTimeout) {
                ClaimOutcome.UncertainTimeout(
                    "配对响应超时, 一次性配对码可能已被消耗. 请在电脑端点击「刷新 5 分钟配对码」后重新扫码"
                )
            } else {
                ClaimOutcome.Rejected(diagnoseOrHumanizeError(winner.endpoint, e))
            }
        } catch (e: Exception) {
            ClaimOutcome.Rejected(diagnoseOrHumanizeError(winner.endpoint, e))
        }
    }

    /**
     * Claims a one-time AES-256-GCM encrypted email account sync bundle from PC using a single-shot
     * non-replayable POST, then decrypts locally using the QR key (never transmitted back over LAN).
     */
    suspend fun claimAccountSyncFromQrJson(
        rawQrJson: String,
        deviceId: String,
        deviceName: String,
        preferredOrigin: String? = null,
    ): AccountSyncClaimOutcome = withContext(Dispatchers.IO) {
        val qr = AccountSyncProtocol.parseQr(rawQrJson).getOrElse { err ->
            return@withContext AccountSyncClaimOutcome.Rejected(err.message ?: "无法识别邮箱同步二维码")
        }

        val validCandidates = mutableListOf<ValidatedEndpoint>()
        var firstPolicyError: String? = null
        for (rawEp in qr.endpoints) {
            when (val res = EndpointPolicy.validate(rawEp)) {
                is EndpointValidationResult.Valid -> {
                    if (validCandidates.none { it.origin == res.endpoint.origin }) {
                        validCandidates.add(res.endpoint)
                    }
                }
                is EndpointValidationResult.Invalid -> {
                    if (firstPolicyError == null) firstPolicyError = res.message
                }
            }
        }
        if (validCandidates.isEmpty()) {
            return@withContext AccountSyncClaimOutcome.Rejected(
                firstPolicyError ?: "同步码中的服务端地址未通过安全策略校验"
            )
        }

        val reachable = coroutineScope {
            validCandidates.map { candidate ->
                async {
                    checkHealth(candidate, fastProbe = true).getOrNull()
                }
            }.awaitAll().filterNotNull()
        }

        if (reachable.isEmpty()) {
            val firstLanCandidate = validCandidates.firstOrNull { it.kind == EndpointKind.PRIVATE_LAN_HTTP }
            val vpnHint = firstLanCandidate?.let { networkProvider.diagnoseLanReachabilityBlock(it.host) }
            if (vpnHint != null) {
                return@withContext AccountSyncClaimOutcome.Rejected(vpnHint)
            }
            val joined = validCandidates.joinToString(" / ") { it.origin }
            val onlyLoopback = validCandidates.all { it.kind == EndpointKind.LOOPBACK_HTTP }
            return@withContext if (onlyLoopback) {
                AccountSyncClaimOutcome.Rejected(
                    "该同步码仅包含电脑本机回环地址 ($joined)，请先在电脑端开启「允许局域网接入」后重新生成同步码"
                )
            } else {
                AccountSyncClaimOutcome.Rejected(
                    "无法连接同步码中的电脑端 ($joined)，请确认手机与电脑处于同一局域网且电脑防火墙已放行"
                )
            }
        }

        val normPreferred = preferredOrigin?.trim()?.trimEnd('/')
        val winner = reachable.minWith(
            compareBy<VerifiedHealth> { if (!normPreferred.isNullOrEmpty() && it.endpoint.origin == normPreferred) 0 else 1 }
                .thenBy { EndpointPolicy.rankPreference(it.endpoint.kind) }
                .thenBy { it.latencyMs }
        )

        val claimBytes = json.encodeToString(
            AccountSyncClaimRequest.serializer(),
            AccountSyncClaimRequest(
                syncId = qr.syncId.trim(),
                claimToken = qr.claimToken.trim(),
                deviceId = deviceId,
                deviceName = deviceName,
            )
        ).encodeToByteArray()

        val claimReq = Request.Builder()
            .url("${winner.endpoint.origin}/api/v1/accounts/sync/claim")
            .header("Cache-Control", "no-store")
            .post(OneShotJsonRequestBody(claimBytes, jsonMediaType))
            .build()

        val singleShotClient = selectTransportClient(winner.endpoint, noRetry = true)
        val startNs = System.nanoTime()
        try {
            singleShotClient.newCall(claimReq).execute().use { resp ->
                val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                if (resp.code in 300..399) {
                    return@withContext AccountSyncClaimOutcome.Rejected("服务端返回重定向响应，已按安全策略拦截")
                }
                val respText = resp.body?.string().orEmpty()
                if (resp.code == 401) {
                    val serverErr = runCatching {
                        json.decodeFromString(AccountSyncClaimResponse.serializer(), respText).error
                    }.getOrDefault("")
                    return@withContext AccountSyncClaimOutcome.Rejected(
                        serverErr.ifBlank { "同步码已过期、已使用或校验失败，请在电脑端重新生成同步二维码" }
                    )
                }
                if (resp.code == 403) {
                    return@withContext AccountSyncClaimOutcome.Rejected("服务端拒绝了当前 Host 校验，请检查服务端允许访问的主机设置")
                }
                if (resp.code != 200) {
                    return@withContext AccountSyncClaimOutcome.Rejected("拉取加密同步包失败 (HTTP ${resp.code})")
                }
                val claimResp = json.decodeFromString(AccountSyncClaimResponse.serializer(), respText)
                if (claimResp.alg != "A256GCM" || claimResp.syncId != qr.syncId.trim()) {
                    return@withContext AccountSyncClaimOutcome.Rejected("加密同步包元数据不匹配，请在电脑端重新生成")
                }
                val bundle = AccountSyncProtocol.decryptBundle(
                    syncId = qr.syncId,
                    keyBase64Url = qr.key,
                    nonceBase64Url = claimResp.nonce,
                    ciphertextBase64Url = claimResp.ciphertext,
                ).getOrElse { err ->
                    return@withContext AccountSyncClaimOutcome.Rejected(err.message ?: "解密同步数据失败")
                }
                AccountSyncClaimOutcome.Success(
                    bundle = bundle,
                    origin = winner.endpoint.origin,
                    latencyMs = latencyMs,
                )
            }
        } catch (e: IOException) {
            val isTimeout = e is SocketTimeoutException ||
                (e is java.io.InterruptedIOException && e.message?.contains("timeout", ignoreCase = true) == true)
            if (isTimeout) {
                AccountSyncClaimOutcome.UncertainTimeout(
                    "同步响应超时，一次性同步码可能已被消耗；请在电脑端重新生成同步二维码后再扫"
                )
            } else {
                AccountSyncClaimOutcome.Rejected(diagnoseOrHumanizeError(winner.endpoint, e))
            }
        } catch (e: Exception) {
            AccountSyncClaimOutcome.Rejected(diagnoseOrHumanizeError(winner.endpoint, e))
        }
    }

    suspend fun ingestSms(
        credentials: PairedServerCredentials,
        payload: SmsIngestRequest,
        epoch: Long,
        redactionEpoch: Long = 0L,
    ): IngestOutcome = withContext(Dispatchers.IO) {
        val validated = when (val check = EndpointPolicy.validate(credentials.origin)) {
            is EndpointValidationResult.Valid -> check.endpoint
            is EndpointValidationResult.Invalid -> {
                return@withContext IngestOutcome.PermanentHttpError(400, check.message)
            }
        }
        val token = credentials.tokenForOrigin(validated.origin)
        if (token != null && !isValidHttpHeaderToken(token)) {
            return@withContext IngestOutcome.PermanentHttpError(401, "本地保存的访问密钥格式无效, 请重新配对")
        }

        val startNs = System.nanoTime()
        try {
            val serializedBytes = json.encodeToString(SmsIngestRequest.serializer(), payload).encodeToByteArray()
            val callTag = RelayCallTag(
                epoch = epoch,
                redactionEpoch = redactionEpoch,
                redacted = payload.redacted,
            )

            fun buildRequest(): Request {
                val builder = Request.Builder()
                    .url("${validated.origin}/api/v1/ingest/sms")
                    .header("Cache-Control", "no-store")
                    .tag(RelayCallTag::class.java, callTag)
                    .post(serializedBytes.toRequestBody(jsonMediaType))
                if (token != null) {
                    builder.header("Authorization", "Bearer $token")
                }
                return builder.build()
            }

            fun runCall(client: OkHttpClient): Response {
                val req = buildRequest()
                return if (epoch > 0L) {
                    // Every attempt (including dead-local-proxy fallback) MUST pass through callGateLock!
                    executeEpochGatedCall(client, callTag, req)
                } else {
                    client.newCall(req).execute()
                }
            }

            val primaryClient = selectTransportClient(validated)
            val resp = try {
                runCall(primaryClient)
            } catch (e: IOException) {
                if (e !is EpochCancelledException &&
                    e !is StaleUnredactedSnapshotException &&
                    e.message?.contains("Canceled", ignoreCase = true) != true &&
                    shouldRetryHttpsWithoutDeadLocalProxy(validated, e)
                ) {
                    runCall(directNoProxyBaseClient)
                } else {
                    throw e
                }
            }

            resp.use { r ->
                val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                if (r.code in 300..399) {
                    return@withContext IngestOutcome.PermanentHttpError(
                        r.code,
                        "服务端返回重定向响应, 已阻断凭据外发"
                    )
                }
                when (r.code) {
                    200 -> {
                        val raw = r.body?.string().orEmpty()
                        val receipt = json.decodeFromString(SmsIngestReceipt.serializer(), raw)
                        when {
                            receipt.accepted && !receipt.duplicate ->
                                IngestOutcome.DeliveredNew(latencyMs = latencyMs, seq = receipt.seq)
                            receipt.accepted && receipt.duplicate ->
                                IngestOutcome.Deduplicated(reason = receipt.reason.ifBlank { "duplicate" })
                            else ->
                                IngestOutcome.RejectedByBusiness(reason = receipt.reason.ifBlank { "rejected" })
                        }
                    }
                    400 -> IngestOutcome.PermanentHttpError(400, "请求格式被服务端拒绝")
                    401 -> IngestOutcome.PermanentHttpError(401, "访问密钥失效或未配置, 请重新扫码配对")
                    403 -> IngestOutcome.PermanentHttpError(403, "服务端拒绝当前 Host 访问")
                    404 -> IngestOutcome.PermanentHttpError(404, "未找到短信上报接口, 请确认服务端版本一致")
                    429, in 500..599 -> IngestOutcome.TransientFailure("服务端暂时繁忙 (HTTP ${r.code}), 等待重试")
                    else -> IngestOutcome.PermanentHttpError(r.code, "上报失败 (HTTP ${r.code})")
                }
            }
        } catch (_: EpochCancelledException) {
            IngestOutcome.CancelledByLifecycle
        } catch (_: StaleUnredactedSnapshotException) {
            IngestOutcome.CancelledByLifecycle
        } catch (e: IOException) {
            if (e.message?.contains("Canceled", ignoreCase = true) == true) {
                IngestOutcome.CancelledByLifecycle
            } else {
                IngestOutcome.TransientFailure(diagnoseOrHumanizeError(validated, e))
            }
        } catch (_: Exception) {
            IngestOutcome.TransientFailure("响应解析异常, 稍后重试")
        }
    }

    /**
     * Sends a lightweight best-effort presence update (`online` | `paused` | `unpaired`) to the paired server.
     * Strictly origin-bound, non-redirecting, zero OTP data, and fast-failing so background battery impact stays minimal.
     */
    suspend fun sendDeviceHeartbeat(
        credentials: PairedServerCredentials,
        deviceId: String,
        deviceName: String,
        status: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanId = deviceId.trim()
        if (cleanId.isEmpty()) return@withContext false
        val validated = when (val check = EndpointPolicy.validate(credentials.origin)) {
            is EndpointValidationResult.Valid -> check.endpoint
            is EndpointValidationResult.Invalid -> return@withContext false
        }
        val token = credentials.tokenForOrigin(validated.origin)
        if (token != null && !isValidHttpHeaderToken(token)) {
            return@withContext false
        }
        val payloadBytes = json.encodeToString(
            DeviceHeartbeatRequest.serializer(),
            DeviceHeartbeatRequest(
                deviceId = cleanId,
                deviceName = deviceName.trim().take(48).ifEmpty { AppPreferences.defaultDeviceName() },
                status = status,
            )
        ).encodeToByteArray()

        val reqBuilder = Request.Builder()
            .url("${validated.origin}/api/v1/devices/heartbeat")
            .header("Cache-Control", "no-store")
            .post(payloadBytes.toRequestBody(jsonMediaType))
        if (token != null) {
            reqBuilder.header("Authorization", "Bearer $token")
        }
        val req = reqBuilder.build()
        val primaryClient = selectTransportClient(validated, noRetry = true, speed = ProbeSpeed.FAST_PAIRING)

        try {
            val response = try {
                primaryClient.newCall(req).execute()
            } catch (e: IOException) {
                if (shouldRetryHttpsWithoutDeadLocalProxy(validated, e)) {
                    directNoProxyBaseClient.newBuilder()
                        .retryOnConnectionFailure(false)
                        .build()
                        .newCall(req)
                        .execute()
                } else {
                    throw e
                }
            }
            response.use { resp ->
                resp.code == 200
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Opens an origin-bound, non-redirecting WebSocket connection to `/ws` using
     * `Authorization: Bearer <token>` header (never embedding secrets in URL query parameters).
     */
    fun openWebSocket(
        credentials: PairedServerCredentials,
        listener: WebSocketListener,
        forceDirectNoProxy: Boolean = false,
        deviceId: String = "",
        smsMonitoring: Boolean = false,
    ): Result<WebSocket> {
        val validated = when (val check = EndpointPolicy.validate(credentials.origin)) {
            is EndpointValidationResult.Valid -> check.endpoint
            is EndpointValidationResult.Invalid -> {
                return Result.failure(IllegalArgumentException(check.message))
            }
        }
        val token = credentials.tokenForOrigin(validated.origin)
        if (token != null && !isValidHttpHeaderToken(token)) {
            return Result.failure(IllegalArgumentException("本地保存的访问密钥格式无效, 请重新配对"))
        }

        val wsScheme = if (validated.scheme == "https") "wss" else "ws"
        val wsOrigin = wsScheme + validated.origin.removePrefix(validated.scheme)
        val reqBuilder = Request.Builder()
            .url("$wsOrigin/ws")
            .header("Cache-Control", "no-store")
        if (token != null) {
            reqBuilder.header("Authorization", "Bearer $token")
        }
        val cleanDevId = deviceId.trim()
        if (cleanDevId.isNotEmpty() && isValidHttpHeaderToken(cleanDevId)) {
            reqBuilder.header("X-Fy1OTP-Device-Id", cleanDevId)
            reqBuilder.header("X-Fy1OTP-Sms-Monitoring", if (smsMonitoring) "1" else "0")
        }

        val baseTransport = if (forceDirectNoProxy && !validated.isLocalOrOverlayHost) {
            directNoProxyBaseClient
        } else {
            selectTransportClient(validated, noRetry = true)
        }
        val wsClient = baseTransport.newBuilder()
            .connectTimeout(5_000, TimeUnit.MILLISECONDS)
            .writeTimeout(10_000, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(0, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        return try {
            Result.success(wsClient.newWebSocket(reqBuilder.build(), listener))
        } catch (e: Exception) {
            Result.failure(IllegalStateException(diagnoseOrHumanizeError(validated, e), e))
        }
    }

    /**
     * Marks an OTP as used on the paired server (`POST /api/v1/otps/{id}/used`).
     * Returns `Success(true)` if newly marked used, `Success(false)` if already used or expired (404),
     * or `Failure` on transport/auth/policy errors.
     */
    suspend fun markOtpUsed(
        credentials: PairedServerCredentials,
        otpId: String,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val cleanId = otpId.trim()
        if (cleanId.isEmpty() || cleanId.contains('/') || cleanId.contains("..")) {
            return@withContext Result.failure(IllegalArgumentException("无效的验证码标识"))
        }
        val validated = when (val check = EndpointPolicy.validate(credentials.origin)) {
            is EndpointValidationResult.Valid -> check.endpoint
            is EndpointValidationResult.Invalid -> {
                return@withContext Result.failure(IllegalArgumentException(check.message))
            }
        }
        val token = credentials.tokenForOrigin(validated.origin)
        if (token != null && !isValidHttpHeaderToken(token)) {
            return@withContext Result.failure(IllegalArgumentException("本地保存的访问密钥格式无效, 请重新配对"))
        }

        val encodedId = URLEncoder.encode(cleanId, StandardCharsets.UTF_8.name())
        val reqBuilder = Request.Builder()
            .url("${validated.origin}/api/v1/otps/$encodedId/used")
            .header("Cache-Control", "no-store")
            .post(ByteArray(0).toRequestBody(null))
        if (token != null) {
            reqBuilder.header("Authorization", "Bearer $token")
        }
        val req = reqBuilder.build()
        val primaryClient = selectTransportClient(validated)

        try {
            val response = try {
                primaryClient.newCall(req).execute()
            } catch (e: IOException) {
                if (shouldRetryHttpsWithoutDeadLocalProxy(validated, e)) {
                    directNoProxyBaseClient.newCall(req).execute()
                } else {
                    throw e
                }
            }

            response.use { resp ->
                when (resp.code) {
                    200 -> {
                        val raw = resp.body?.string().orEmpty()
                        val parsed = if (raw.isBlank()) {
                            MarkOtpUsedResponse(changed = true)
                        } else {
                            json.decodeFromString(MarkOtpUsedResponse.serializer(), raw)
                        }
                        Result.success(parsed.changed)
                    }
                    404 -> Result.success(false)
                    401 -> Result.failure(IllegalStateException("访问密钥失效或未配置, 请重新扫码配对"))
                    403 -> Result.failure(IllegalStateException("服务端拒绝当前 Host 访问"))
                    in 300..399 -> Result.failure(IllegalStateException("服务端返回重定向响应, 已阻断凭据外发"))
                    else -> Result.failure(IllegalStateException("标记已读失败 (HTTP ${resp.code})"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException(diagnoseOrHumanizeError(validated, e)))
        }
    }

    /**
     * Fetches currently active unused OTPs (`GET /api/v1/otps?includeUsed=false`).
     * Used ONLY for process-kill RAM-miss recovery in `CopyOtpActivity` (strict 2.5s budget).
     */
    suspend fun fetchActiveOtps(
        credentials: PairedServerCredentials,
    ): Result<List<ServerOtpDto>> = withContext(Dispatchers.IO) {
        val validated = when (val check = EndpointPolicy.validate(credentials.origin)) {
            is EndpointValidationResult.Valid -> check.endpoint
            is EndpointValidationResult.Invalid -> {
                return@withContext Result.failure(IllegalArgumentException(check.message))
            }
        }
        val token = credentials.tokenForOrigin(validated.origin)
        if (token != null && !isValidHttpHeaderToken(token)) {
            return@withContext Result.failure(IllegalArgumentException("本地保存的访问密钥格式无效, 请重新配对"))
        }

        val reqBuilder = Request.Builder()
            .url("${validated.origin}/api/v1/otps?includeUsed=false")
            .header("Cache-Control", "no-store")
            .get()
        if (token != null) {
            reqBuilder.header("Authorization", "Bearer $token")
        }
        val req = reqBuilder.build()
        val primaryClient = selectTransportClient(validated, noRetry = true, speed = ProbeSpeed.REACHABILITY_2500MS)

        try {
            val response = try {
                primaryClient.newCall(req).execute()
            } catch (e: IOException) {
                if (shouldRetryHttpsWithoutDeadLocalProxy(validated, e)) {
                    directNoProxyBaseClient.newBuilder()
                        .connectTimeout(1_500, TimeUnit.MILLISECONDS)
                        .readTimeout(2_000, TimeUnit.MILLISECONDS)
                        .callTimeout(2_500, TimeUnit.MILLISECONDS)
                        .retryOnConnectionFailure(false)
                        .build()
                        .newCall(req)
                        .execute()
                } else {
                    throw e
                }
            }

            response.use { resp ->
                when (resp.code) {
                    200 -> {
                        val raw = resp.body?.string().orEmpty()
                        val parsed = json.decodeFromString(OtpListResponse.serializer(), raw)
                        val active = parsed.items.filter { item ->
                            item.usedAt == null && item.id.isNotBlank() && item.code.isNotBlank()
                        }
                        Result.success(active)
                    }
                    401 -> Result.failure(IllegalStateException("访问密钥失效或未配置, 请重新扫码配对"))
                    403 -> Result.failure(IllegalStateException("服务端拒绝当前 Host 访问"))
                    in 300..399 -> Result.failure(IllegalStateException("服务端返回重定向响应, 已阻断凭据外发"))
                    else -> Result.failure(IllegalStateException("拉取验证码失败 (HTTP ${resp.code})"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException(diagnoseOrHumanizeError(validated, e)))
        }
    }

    /**
     * Wakes all enabled email accounts on the paired server (`POST /api/v1/accounts/check-now`).
     */
    suspend fun checkAllAccountsNow(
        credentials: PairedServerCredentials,
    ): Result<Int> = withContext(Dispatchers.IO) {
        val validated = when (val check = EndpointPolicy.validate(credentials.origin)) {
            is EndpointValidationResult.Valid -> check.endpoint
            is EndpointValidationResult.Invalid -> {
                return@withContext Result.failure(IllegalArgumentException(check.message))
            }
        }
        val token = credentials.tokenForOrigin(validated.origin)
        if (token != null && !isValidHttpHeaderToken(token)) {
            return@withContext Result.failure(IllegalArgumentException("本地保存的访问密钥格式无效, 请重新配对"))
        }

        val reqBuilder = Request.Builder()
            .url("${validated.origin}/api/v1/accounts/check-now")
            .header("Cache-Control", "no-store")
            .post(ByteArray(0).toRequestBody(null))
        if (token != null) {
            reqBuilder.header("Authorization", "Bearer $token")
        }
        val req = reqBuilder.build()
        val primaryClient = selectTransportClient(validated, noRetry = true, speed = ProbeSpeed.REACHABILITY_2500MS)

        try {
            val response = try {
                primaryClient.newCall(req).execute()
            } catch (e: IOException) {
                if (shouldRetryHttpsWithoutDeadLocalProxy(validated, e)) {
                    directNoProxyBaseClient.newBuilder()
                        .connectTimeout(1_500, TimeUnit.MILLISECONDS)
                        .readTimeout(2_000, TimeUnit.MILLISECONDS)
                        .callTimeout(2_500, TimeUnit.MILLISECONDS)
                        .retryOnConnectionFailure(false)
                        .build()
                        .newCall(req)
                        .execute()
                } else {
                    throw e
                }
            }

            response.use { resp ->
                when (resp.code) {
                    200 -> {
                        val raw = resp.body?.string().orEmpty()
                        val parsed = if (raw.isBlank()) {
                            CheckAllAccountsResponse(triggered = 0)
                        } else {
                            json.decodeFromString(CheckAllAccountsResponse.serializer(), raw)
                        }
                        Result.success(parsed.triggered.coerceAtLeast(0))
                    }
                    401 -> Result.failure(IllegalStateException("访问密钥失效或未配置, 请重新扫码配对"))
                    403 -> Result.failure(IllegalStateException("服务端拒绝当前 Host 访问"))
                    in 300..399 -> Result.failure(IllegalStateException("服务端返回重定向响应, 已阻断凭据外发"))
                    else -> Result.failure(IllegalStateException("触发服务端刷新失败 (HTTP ${resp.code})"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException(diagnoseOrHumanizeError(validated, e)))
        }
    }

    internal fun shouldUseDirectNoProxyFallbackForHttps(
        credentials: PairedServerCredentials,
        err: Throwable,
    ): Boolean {
        val validated = (EndpointPolicy.validate(credentials.origin) as? EndpointValidationResult.Valid)
            ?.endpoint ?: return false
        return shouldRetryHttpsWithoutDeadLocalProxy(validated, err)
    }

    private fun diagnoseOrHumanizeError(endpoint: ValidatedEndpoint, err: Throwable): String {
        if (endpoint.isPrivateLanHost &&
            (err is SocketTimeoutException ||
                (err is java.io.InterruptedIOException && err.message?.contains("timeout", ignoreCase = true) == true) ||
                err is IOException && err !is ConnectException && err !is SSLException)
        ) {
            networkProvider.diagnoseLanReachabilityBlock(endpoint.host)?.let { return it }
        }
        return humanizeNetworkError(err)
    }

    companion object {
        fun isValidHttpHeaderToken(token: String): Boolean {
            if (token.isEmpty() || token.length > 512) return false
            return token.all { ch -> ch.code in 0x21..0x7E }
        }

        fun humanizeNetworkError(err: Throwable): String = when (err) {
            is SocketTimeoutException -> "连接服务端超时, 请确认电脑端服务正在运行且已放行防火墙"
            is ConnectException -> "连接被拒绝, 请确认服务端已启动并开启了局域网监听"
            is UnknownHostException -> "无法解析服务端主机地址, 请检查网络或 IP 输入"
            is SSLException -> "TLS 证书或加密握手校验失败"
            else -> "网络连接失败, 请确认手机与服务端网络连通"
        }
    }
}
