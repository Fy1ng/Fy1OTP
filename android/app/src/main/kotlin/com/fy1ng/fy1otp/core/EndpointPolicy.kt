package com.fy1ng.fy1otp.core

import java.net.URI

enum class EndpointKind {
    HTTPS,
    PRIVATE_LAN_HTTP,
    TAILSCALE_CGNAT_HTTP,
    LOOPBACK_HTTP,
}

data class ValidatedEndpoint(
    val origin: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val kind: EndpointKind,
) {
    val isCleartextLan: Boolean
        get() = kind == EndpointKind.PRIVATE_LAN_HTTP

    /** True for RFC1918 IPv4 or IPv6 ULA literal hosts regardless of http:// or https:// scheme. */
    val isPrivateLanHost: Boolean
        get() = EndpointPolicy.isPrivateLanLiteral(host)

    /** True for private LAN, Tailscale/CGNAT (100.64/10), or loopback literals regardless of scheme. */
    val isLocalOrOverlayHost: Boolean
        get() = isPrivateLanHost ||
            EndpointPolicy.isTailscaleCgnatIpv4(host) ||
            EndpointPolicy.isLoopbackLiteral(host)
}

sealed interface EndpointValidationResult {
    data class Valid(val endpoint: ValidatedEndpoint) : EndpointValidationResult
    data class Invalid(val message: String) : EndpointValidationResult
}

/**
 * Enforces Fy1OTP's transport security boundary without triggering DNS lookups:
 * - Public IPs and DNS domain names MUST use HTTPS.
 * - Cleartext HTTP is permitted ONLY for literal private RFC1918 IPv4, Tailscale CGNAT (100.64.0.0/10),
 *   IPv6 ULA (fc00::/7), or loopback (localhost / 127.0.0.0/8 / ::1).
 */
object EndpointPolicy {

    fun validate(rawUrl: String): EndpointValidationResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return EndpointValidationResult.Invalid("请输入服务端地址 (例如 http://192.168.1.10:18492)")
        }
        val withScheme = if (!trimmed.contains("://")) {
            return EndpointValidationResult.Invalid("地址需包含协议头 http:// 或 https://")
        } else {
            trimmed
        }

        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return EndpointValidationResult.Invalid("服务端地址格式无效, 请检查括号与端口号")
        }

        val scheme = uri.scheme?.lowercase()?.trim().orEmpty()
        if (scheme != "http" && scheme != "https") {
            return EndpointValidationResult.Invalid("仅支持 http:// 或 https:// 协议")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return EndpointValidationResult.Invalid("服务端地址禁止在 URL 中夹带用户名或密码")
        }
        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.isNotEmpty() && rawPath != "/") {
            return EndpointValidationResult.Invalid("请填写服务端根地址 (例如 http://192.168.1.10:18492), 不要包含接口路径")
        }
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) {
            return EndpointValidationResult.Invalid("服务端根地址不应包含查询参数或锚点")
        }

        val rawHost = uri.host?.trim()?.lowercase().orEmpty()
        if (rawHost.isEmpty()) {
            return EndpointValidationResult.Invalid("无法解析服务端主机地址或端口号")
        }

        val defaultPort = if (scheme == "https") 443 else 80
        val effectivePort = if (uri.port == -1) defaultPort else uri.port
        if (effectivePort !in 1..65535) {
            return EndpointValidationResult.Invalid("端口号超出有效范围 (1-65535)")
        }

        val hostForOrigin = if (rawHost.contains(':') && !rawHost.startsWith("[")) {
            "[$rawHost]"
        } else {
            rawHost
        }
        val bareHost = hostForOrigin.removeSurrounding("[", "]")

        val kind = if (scheme == "https") {
            EndpointKind.HTTPS
        } else {
            when {
                isLoopbackLiteral(bareHost) -> EndpointKind.LOOPBACK_HTTP
                isPrivateRfc1918Ipv4(bareHost) || isIpv6UlaLiteral(bareHost) -> EndpointKind.PRIVATE_LAN_HTTP
                isTailscaleCgnatIpv4(bareHost) -> EndpointKind.TAILSCALE_CGNAT_HTTP
                else -> {
                    return EndpointValidationResult.Invalid(
                        "公网或域名地址必须使用 HTTPS 加密连接; 明文 HTTP 仅允许局域网或 Tailscale 私网 IP"
                    )
                }
            }
        }

        val portSuffix = if ((scheme == "http" && effectivePort == 80) || (scheme == "https" && effectivePort == 443)) {
            ""
        } else {
            ":$effectivePort"
        }
        val canonicalOrigin = "$scheme://$hostForOrigin$portSuffix"

        return EndpointValidationResult.Valid(
            ValidatedEndpoint(
                origin = canonicalOrigin,
                scheme = scheme,
                host = bareHost,
                port = effectivePort,
                kind = kind,
            )
        )
    }

    fun rankPreference(kind: EndpointKind): Int = when (kind) {
        EndpointKind.HTTPS -> 0
        EndpointKind.PRIVATE_LAN_HTTP -> 1
        EndpointKind.TAILSCALE_CGNAT_HTTP -> 2
        EndpointKind.LOOPBACK_HTTP -> 3
    }

    fun isPrivateRfc1918Ipv4(host: String): Boolean {
        val octets = parseIpv4Octets(host) ?: return false
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }

    fun isTailscaleCgnatIpv4(host: String): Boolean {
        val octets = parseIpv4Octets(host) ?: return false
        return octets[0] == 100 && octets[1] in 64..127
    }

    fun isLoopbackLiteral(host: String): Boolean {
        if (host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") {
            return true
        }
        val octets = parseIpv4Octets(host) ?: return false
        return octets[0] == 127
    }

    fun isPrivateLanLiteral(host: String): Boolean {
        val bare = host.trim().removeSurrounding("[", "]")
        return isPrivateRfc1918Ipv4(bare) || isIpv6UlaLiteral(bare)
    }

    private fun isIpv6UlaLiteral(host: String): Boolean {
        if (!host.contains(':')) return false
        val firstGroup = host.substringBefore(':').lowercase()
        if (firstGroup.length !in 2..4) return false
        val value = firstGroup.toIntOrNull(16) ?: return false
        val highByte = if (firstGroup.length <= 2) value else (value shr 8)
        return (highByte and 0xFE) == 0xFC
    }

    fun parseIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || (p.length > 1 && p[0] == '0')) {
                return null
            }
            if (!p.all { it in '0'..'9' }) return null
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            out[i] = n
        }
        return out
    }
}
