package com.fy1ng.fy1otp.imap

import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.SystemMonotonicClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class MicrosoftDeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSec: Int,
    val intervalSec: Int,
    val expiresAtWallMs: Long,
) {
    override fun toString(): String =
        "MicrosoftDeviceCodeResponse(userCode=$userCode, verificationUri=$verificationUri, " +
            "expiresInSec=$expiresInSec, intervalSec=$intervalSec, expiresAtWallMs=$expiresAtWallMs)"
}

data class MicrosoftOAuthTokenResult(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtWallMs: Long,
) {
    override fun toString(): String =
        "MicrosoftOAuthTokenResult(accessToken=***, refreshToken=***, expiresAtWallMs=$expiresAtWallMs)"
}

sealed class DeviceCodePollOutcome {
    data class Authorized(val token: MicrosoftOAuthTokenResult) : DeviceCodePollOutcome()
    data object Pending : DeviceCodePollOutcome()
    data object SlowDown : DeviceCodePollOutcome()
    data class Failed(val message: String, val expired: Boolean = false) : DeviceCodePollOutcome()
}

class MicrosoftOAuthPermanentException(message: String) : IOException(message)

class MicrosoftOAuthTransientException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

@Serializable
private data class RawDeviceCodeDto(
    @SerialName("device_code") val deviceCode: String = "",
    @SerialName("user_code") val userCode: String = "",
    @SerialName("verification_uri") val verificationUri: String = "",
    @SerialName("expires_in") val expiresIn: Int = 900,
    @SerialName("interval") val interval: Int = 5,
)

@Serializable
private data class RawTokenDto(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("expires_in") val expiresIn: Long = 3600L,
)

@Serializable
private data class RawOAuthErrorDto(
    @SerialName("error") val error: String = "",
    @SerialName("error_description") val errorDescription: String = "",
)

/**
 * Pure-local Microsoft Identity Platform OAuth2 Device Code & Refresh Token client.
 *
 * Uses a dedicated public-Internet OkHttpClient (following system network/VPN routing and
 * generous public-WAN timeouts, NEVER bound to LAN-only sockets) so Outlook personal & M365 EDU
 * mailboxes authenticate directly from the phone with zero cloud relay.
 */
class MicrosoftOAuthClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val normalizedBase = baseUrl.trimEnd('/')

    suspend fun startDeviceCode(clientId: String = ""): Result<MicrosoftDeviceCodeResponse> {
        val effClientId = effectiveClientId(clientId)
        val body = FormBody.Builder()
            .add("client_id", effClientId)
            .add("scope", MICROSOFT_IMAP_SCOPE)
            .build()
        val req = Request.Builder()
            .url("$normalizedBase/devicecode")
            .post(body)
            .header("Accept", "application/json")
            .build()

        return try {
            executeCancellable(req).use { resp ->
                val rawBody = resp.body?.string().orEmpty().take(MAX_BODY_CHARS)
                if (!resp.isSuccessful) {
                    val err = parseError(rawBody)
                    val msg = formatFriendlyError(err.error, err.errorDescription, resp.code)
                    return Result.failure(MicrosoftOAuthTransientException(msg))
                }
                val parsed = json.decodeFromString(RawDeviceCodeDto.serializer(), rawBody)
                if (parsed.deviceCode.isBlank() || parsed.userCode.isBlank() || parsed.verificationUri.isBlank()) {
                    return Result.failure(
                        MicrosoftOAuthTransientException("微软返回的设备码响应不完整，请稍后重试")
                    )
                }
                val expiresIn = if (parsed.expiresIn > 0) parsed.expiresIn else 900
                val interval = if (parsed.interval >= 2) parsed.interval else 5
                Result.success(
                    MicrosoftDeviceCodeResponse(
                        deviceCode = parsed.deviceCode,
                        userCode = parsed.userCode,
                        verificationUri = parsed.verificationUri,
                        expiresInSec = expiresIn,
                        intervalSec = interval,
                        expiresAtWallMs = clock.currentWallTimeMs() + expiresIn * 1_000L,
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(
                MicrosoftOAuthTransientException("请求微软设备码失败，请检查网络连接", e)
            )
        }
    }

    suspend fun pollDeviceCodeOnce(
        clientId: String,
        deviceCode: String,
    ): DeviceCodePollOutcome {
        val effClientId = effectiveClientId(clientId)
        val body = FormBody.Builder()
            .add("grant_type", DEVICE_CODE_GRANT_TYPE)
            .add("client_id", effClientId)
            .add("device_code", deviceCode)
            .build()
        val req = Request.Builder()
            .url("$normalizedBase/token")
            .post(body)
            .header("Accept", "application/json")
            .build()

        return try {
            executeCancellable(req).use { resp ->
                val rawBody = resp.body?.string().orEmpty().take(MAX_BODY_CHARS)
                if (resp.isSuccessful) {
                    val tok = parseToken(rawBody)
                        ?: return DeviceCodePollOutcome.Failed("微软返回的授权令牌缺少访问凭据")
                    return DeviceCodePollOutcome.Authorized(tok)
                }
                val err = parseError(rawBody)
                when (err.error.lowercase(Locale.US)) {
                    "authorization_pending" -> DeviceCodePollOutcome.Pending
                    "slow_down" -> DeviceCodePollOutcome.SlowDown
                    "expired_token" -> DeviceCodePollOutcome.Failed(
                        message = "设备码已过期，请重新点击获取授权码",
                        expired = true,
                    )
                    "access_denied" -> DeviceCodePollOutcome.Failed("您取消了微软账号授权")
                    "bad_verification_code" -> DeviceCodePollOutcome.Failed("设备码无效，请重新获取")
                    else -> DeviceCodePollOutcome.Failed(
                        formatFriendlyError(err.error, err.errorDescription, resp.code)
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            // Tolerate brief network blips while user switches to browser to approve sign-in.
            DeviceCodePollOutcome.Pending
        } catch (_: Exception) {
            DeviceCodePollOutcome.Failed("轮询微软授权状态时出现异常，请重试")
        }
    }

    suspend fun refreshAccessToken(
        clientId: String,
        refreshToken: String,
    ): Result<MicrosoftOAuthTokenResult> {
        val cleanRefresh = refreshToken.trim()
        if (cleanRefresh.isEmpty()) {
            return Result.failure(MicrosoftOAuthPermanentException("缺少微软刷新令牌，请重新授权"))
        }
        val effClientId = effectiveClientId(clientId)
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", effClientId)
            .add("refresh_token", cleanRefresh)
            .add("scope", MICROSOFT_IMAP_SCOPE)
            .build()
        val req = Request.Builder()
            .url("$normalizedBase/token")
            .post(body)
            .header("Accept", "application/json")
            .build()

        return try {
            executeCancellable(req).use { resp ->
                val rawBody = resp.body?.string().orEmpty().take(MAX_BODY_CHARS)
                if (resp.isSuccessful) {
                    val tok = parseToken(rawBody, fallbackRefreshToken = cleanRefresh)
                        ?: return Result.failure(
                            MicrosoftOAuthTransientException("刷新令牌响应缺少访问凭据")
                        )
                    return Result.success(tok)
                }
                val err = parseError(rawBody)
                val msg = formatFriendlyError(err.error, err.errorDescription, resp.code)
                if (isPermanentError(err.error, err.errorDescription)) {
                    Result.failure(MicrosoftOAuthPermanentException(msg))
                } else {
                    Result.failure(MicrosoftOAuthTransientException(msg))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(MicrosoftOAuthTransientException("刷新微软授权令牌网络失败", e))
        }
    }

    private suspend fun executeCancellable(request: Request): Response {
        val call = httpClient.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        runCatching { response.close() }
                    }
                }
            })
        }
    }

    private fun parseToken(
        rawBody: String,
        fallbackRefreshToken: String = "",
    ): MicrosoftOAuthTokenResult? {
        val parsed = runCatching {
            json.decodeFromString(RawTokenDto.serializer(), rawBody)
        }.getOrNull() ?: return null
        if (parsed.accessToken.isBlank()) return null
        val expiresIn = if (parsed.expiresIn > 0L) parsed.expiresIn else 3600L
        val effectiveRefresh = parsed.refreshToken.trim().ifEmpty { fallbackRefreshToken }
        return MicrosoftOAuthTokenResult(
            accessToken = parsed.accessToken,
            refreshToken = effectiveRefresh,
            expiresAtWallMs = clock.currentWallTimeMs() + expiresIn * 1_000L,
        )
    }

    private fun parseError(rawBody: String): RawOAuthErrorDto {
        return runCatching {
            json.decodeFromString(RawOAuthErrorDto.serializer(), rawBody)
        }.getOrElse { RawOAuthErrorDto() }
    }

    private fun formatFriendlyError(errorCode: String, errorDesc: String, httpCode: Int): String {
        val code = errorCode.trim().lowercase(Locale.US)
        return when (code) {
            "invalid_grant" -> "微软授权已过期或被撤销，请重新授权"
            "interaction_required", "consent_required", "login_required" ->
                "微软账号需要重新确认登录或管理员同意，请重新授权"
            "unauthorized_client", "invalid_client" -> "OAuth 应用 ID 无效或未启用公共客户端权限"
            "invalid_scope" -> "当前账号不允许 IMAP 访问权限"
            else -> {
                val firstLine = errorDesc.lineSequence().firstOrNull()?.trim().orEmpty().take(90)
                when {
                    code.isNotEmpty() && firstLine.isNotEmpty() -> "$code: $firstLine"
                    code.isNotEmpty() -> "微软授权失败 ($code)"
                    else -> "微软授权请求失败 (HTTP $httpCode)"
                }
            }
        }
    }

    companion object {
        const val DEFAULT_CLIENT_ID = "0c791fc4-831c-4fe7-9df9-3d5e6ea3e003"
        const val MICROSOFT_IMAP_SCOPE = "offline_access https://outlook.office.com/IMAP.AccessAsUser.All"
        const val DEFAULT_BASE_URL = "https://login.microsoftonline.com/common/oauth2/v2.0"
        private const val DEVICE_CODE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        private const val MAX_BODY_CHARS = 65_536

        fun effectiveClientId(customClientId: String): String =
            customClientId.trim().ifEmpty { DEFAULT_CLIENT_ID }

        fun isPermanentError(errorCode: String, errorDescription: String = ""): Boolean {
            val code = errorCode.trim().lowercase(Locale.US)
            if (code in setOf(
                    "invalid_grant",
                    "unauthorized_client",
                    "invalid_client",
                    "deleted_client",
                    "interaction_required",
                    "consent_required",
                    "login_required",
                    "invalid_scope",
                )
            ) {
                return true
            }
            val desc = errorDescription.lowercase(Locale.US)
            return desc.contains("invalid_grant") ||
                desc.contains("aadsts70000") ||
                desc.contains("aadsts50173") ||
                desc.contains("aadsts65001")
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
