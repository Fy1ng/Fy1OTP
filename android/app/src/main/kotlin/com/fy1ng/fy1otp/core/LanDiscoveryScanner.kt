package com.fy1ng.fy1otp.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.SecureRandom

data class DiscoveredLanServer(
    val endpoint: ValidatedEndpoint,
    val version: String,
    val authRequired: Boolean,
    val latencyMs: Long,
)

@Serializable
private data class DiscoverProbePacket(
    val op: String = "discover",
    val service: String = "fy1otp",
    val v: Int = 1,
    val nonce: String,
)

@Serializable
private data class AnnounceReplyPacket(
    val op: String = "",
    val service: String = "",
    val v: Int = 0,
    val nonce: String = "",
    val port: Int = 0,
    val version: String = "",
    val authRequired: Boolean = false,
)

/**
 * UDP 18493 LAN scanner matching server/internal/discovery/discovery.go:
 * - Second burst fires at >= 420ms (safely above server's 350ms per-IP cooldown).
 * - Accepts only matching nonces from RFC1918 IPv4 peers.
 * - Cross-verifies every candidate via strict non-redirecting HTTP GET /api/v1/health.
 * - Never auto-authorizes or attaches existing tokens to discovered endpoints.
 */
class LanDiscoveryScanner(
    private val apiClient: Fy1OtpApiClient,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val random = SecureRandom()

    suspend fun scan(
        discoveryPort: Int = 18493,
        totalWindowMs: Long = 1_050L,
        retryAtMs: Long = 420L,
    ): Result<List<DiscoveredLanServer>> = withContext(Dispatchers.IO) {
        val nonceBytes = ByteArray(8)
        random.nextBytes(nonceBytes)
        val nonce = nonceBytes.joinToString("") { "%02x".format(it) }

        val probeBytes = json.encodeToString(
            DiscoverProbePacket.serializer(),
            DiscoverProbePacket(nonce = nonce)
        ).encodeToByteArray()
        if (probeBytes.size > 256) {
            return@withContext Result.failure(IllegalStateException("探测包长度超出协议限制"))
        }

        val targets = collectBroadcastTargets()
        val rawCandidates = linkedMapOf<String, ValidatedEndpoint>()

        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true

                fun sendBurst() {
                    for (target in targets) {
                        try {
                            socket.send(DatagramPacket(probeBytes, probeBytes.size, target, discoveryPort))
                        } catch (_: Exception) {
                            // Ignore individual down/restricted interfaces.
                        }
                    }
                }

                val startMs = System.nanoTime() / 1_000_000L
                val deadlineMs = startMs + totalWindowMs
                var retried = false
                sendBurst()

                val recvBuf = ByteArray(257)
                while (true) {
                    val nowMs = System.nanoTime() / 1_000_000L
                    if (!retried && nowMs - startMs >= retryAtMs) {
                        retried = true
                        sendBurst()
                    }
                    val remainingMs = deadlineMs - nowMs
                    if (remainingMs <= 0L || rawCandidates.size >= 16) break

                    val nextSliceMs = if (!retried) {
                        minOf(remainingMs, (retryAtMs - (nowMs - startMs)).coerceAtLeast(30L))
                    } else {
                        remainingMs
                    }
                    socket.soTimeout = nextSliceMs.toInt().coerceAtLeast(25)

                    val packet = DatagramPacket(recvBuf, recvBuf.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }

                    val len = packet.length
                    if (len <= 0 || len > 256) continue
                    val senderAddr = packet.address as? Inet4Address ?: continue
                    val senderIp = senderAddr.hostAddress ?: continue
                    if (!EndpointPolicy.isPrivateRfc1918Ipv4(senderIp)) continue

                    val ann = try {
                        json.decodeFromString(AnnounceReplyPacket.serializer(), recvBuf.decodeToString(0, len))
                    } catch (_: Exception) {
                        continue
                    }
                    if (ann.op != "announce" || ann.service != "fy1otp" || ann.v != 1 || ann.nonce != nonce) {
                        continue
                    }
                    if (ann.port !in 1..65535) continue

                    val candidateUrl = "http://$senderIp:${ann.port}"
                    val validated = (EndpointPolicy.validate(candidateUrl) as? EndpointValidationResult.Valid)?.endpoint
                        ?: continue
                    rawCandidates.putIfAbsent(validated.origin, validated)
                }
            }
        } catch (e: Exception) {
            return@withContext Result.failure(
                IllegalStateException("局域网广播扫描受限, 请确认已连接 Wi-Fi 或直接扫码配对")
            )
        }

        if (rawCandidates.isEmpty()) {
            return@withContext Result.success(emptyList())
        }

        val verified = coroutineScope {
            rawCandidates.values.map { ep ->
                async {
                    apiClient.checkHealth(ep, fastProbe = true).getOrNull()?.let { health ->
                        DiscoveredLanServer(
                            endpoint = health.endpoint,
                            version = health.version,
                            authRequired = health.authRequired,
                            latencyMs = health.latencyMs,
                        )
                    }
                }
            }.awaitAll().filterNotNull()
        }.sortedBy { it.endpoint.origin }

        Result.success(verified)
    }

    private fun collectBroadcastTargets(): List<InetAddress> {
        val seen = linkedSetOf<String>()
        val out = mutableListOf<InetAddress>()

        fun addIp(ip: String) {
            if (seen.add(ip)) {
                try {
                    out.add(InetAddress.getByName(ip))
                } catch (_: Exception) {
                }
            }
        }

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val lowName = iface.name.lowercase()
                if (virtualInterfaceKeywords.any { lowName.contains(it) }) continue

                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address as? Inet4Address ?: continue
                    val ipStr = addr.hostAddress ?: continue
                    if (!EndpointPolicy.isPrivateRfc1918Ipv4(ipStr)) continue
                    val bcast = ia.broadcast as? Inet4Address
                    if (bcast?.hostAddress != null) {
                        addIp(bcast.hostAddress!!)
                    }
                }
            }
        } catch (_: Exception) {
        }

        addIp("255.255.255.255")
        return out
    }

    companion object {
        private val virtualInterfaceKeywords = listOf(
            "tun", "tap", "wg", "tailscale", "zerotier", "clash", "mihomo", "sing-box",
            "docker", "veth", "br-", "rmnet", "ccmni", "dummy", "lo"
        )
    }
}
