package com.fy1ng.fy1otp.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlin.coroutines.coroutineContext

enum class LanDiscoveryVia {
    UDP,
    SUBNET_UNICAST,
}

data class DiscoveredLanServer(
    val endpoint: ValidatedEndpoint,
    val version: String,
    val authRequired: Boolean,
    val latencyMs: Long,
    val via: LanDiscoveryVia = LanDiscoveryVia.UDP,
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
 * Two-stage LAN discovery scanner matching server/internal/discovery/discovery.go:
 * - Stage 1 (UDP 18493): Binds DatagramSockets directly to active non-VPN physical Wi-Fi/Ethernet
 *   networks (plus fallback socket), firing a second burst at >= 420ms (above server's 350ms cooldown).
 * - Stage 2 (Opt-in /24 Unicast HTTP Probe on port 18492 when `includeSubnetFallback == true` and Stage 1 found 0):
 *   Bounded 32-way concurrent `/api/v1/health` probe across up to 2 active physical Wi-Fi/Ethernet `/24` slices,
 *   defeating VPN TUN broadcast blackholes and router broadcast/multicast filters (LocalSend staged-scan strategy).
 * - Never auto-authorizes or attaches existing tokens to discovered endpoints.
 */
class LanDiscoveryScanner(
    private val apiClient: Fy1OtpApiClient,
    private val networkProvider: LanNetworkProvider = NoOpLanNetworkProvider,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val random = SecureRandom()

    suspend fun scan(
        discoveryPort: Int = 18493,
        fallbackHttpPort: Int = 18492,
        includeSubnetFallback: Boolean = false,
        totalWindowMs: Long = 950L,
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

        val physicalSubnets = networkProvider.activePhysicalIpv4Subnets()
        val targets = collectBroadcastTargets(physicalSubnets)
        val rawCandidates = linkedMapOf<String, ValidatedEndpoint>()

        val sockets = networkProvider.openDiscoveryUdpSockets()
        if (sockets.isEmpty() && !includeSubnetFallback) {
            return@withContext Result.failure(
                IllegalStateException("局域网广播扫描受限, 请确认已连接 Wi-Fi 或直接扫码配对")
            )
        }

        try {
            if (sockets.isNotEmpty()) {
                runUdpStage(
                    sockets = sockets,
                    targets = targets,
                    probeBytes = probeBytes,
                    nonce = nonce,
                    discoveryPort = discoveryPort,
                    totalWindowMs = totalWindowMs,
                    retryAtMs = retryAtMs,
                    outCandidates = rawCandidates,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            if (!includeSubnetFallback) {
                return@withContext Result.failure(
                    IllegalStateException("局域网广播扫描受限, 请确认已连接 Wi-Fi 或直接扫码配对")
                )
            }
        } finally {
            for (s in sockets) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
        }

        coroutineContext.ensureActive()

        if (rawCandidates.isNotEmpty()) {
            val verified = coroutineScope {
                rawCandidates.values.map { ep ->
                    async {
                        apiClient.checkHealth(ep, fastProbe = true).getOrNull()?.let { health ->
                            DiscoveredLanServer(
                                endpoint = health.endpoint,
                                version = health.version,
                                authRequired = health.authRequired,
                                latencyMs = health.latencyMs,
                                via = LanDiscoveryVia.UDP,
                            )
                        }
                    }
                }.awaitAll().filterNotNull()
            }.sortedBy { it.endpoint.origin }

            if (verified.isNotEmpty()) {
                return@withContext Result.success(verified)
            }
        }

        if (!includeSubnetFallback || physicalSubnets.isEmpty()) {
            return@withContext Result.success(emptyList())
        }

        coroutineContext.ensureActive()
        val subnetFound = scanPhysicalSubnetsUnicast(physicalSubnets, fallbackHttpPort)
        Result.success(subnetFound)
    }

    private suspend fun runUdpStage(
        sockets: List<DatagramSocket>,
        targets: List<InetAddress>,
        probeBytes: ByteArray,
        nonce: String,
        discoveryPort: Int,
        totalWindowMs: Long,
        retryAtMs: Long,
        outCandidates: MutableMap<String, ValidatedEndpoint>,
    ) {
        fun sendBurst() {
            for (socket in sockets) {
                for (target in targets) {
                    try {
                        socket.send(DatagramPacket(probeBytes, probeBytes.size, target, discoveryPort))
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val startMs = System.nanoTime() / 1_000_000L
        val deadlineMs = startMs + totalWindowMs
        var retried = false
        sendBurst()

        val recvBuf = ByteArray(257)
        while (true) {
            coroutineContext.ensureActive()
            val nowMs = System.nanoTime() / 1_000_000L
            if (!retried && nowMs - startMs >= retryAtMs) {
                retried = true
                sendBurst()
            }
            val remainingMs = deadlineMs - nowMs
            if (remainingMs <= 0L || outCandidates.size >= 16) break

            val perSocketSliceMs = (if (!retried) {
                minOf(remainingMs, (retryAtMs - (nowMs - startMs)).coerceAtLeast(30L))
            } else {
                remainingMs
            } / sockets.size.coerceAtLeast(1)).toInt().coerceIn(25, 250)

            for (socket in sockets) {
                coroutineContext.ensureActive()
                if ((System.nanoTime() / 1_000_000L) >= deadlineMs || outCandidates.size >= 16) break
                socket.soTimeout = perSocketSliceMs
                val packet = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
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
                synchronized(outCandidates) {
                    outCandidates.putIfAbsent(validated.origin, validated)
                }
            }
        }
    }

    private suspend fun scanPhysicalSubnetsUnicast(
        subnets: List<PhysicalIpv4Subnet>,
        httpPort: Int,
    ): List<DiscoveredLanServer> = coroutineScope {
        val candidateIps = linkedSetOf<String>()
        val selfIps = subnets.map { it.localIp }.toSet()

        for (sub in subnets.take(2)) {
            val octets = EndpointPolicy.parseIpv4Octets(sub.localIp) ?: continue
            val prefix = "${octets[0]}.${octets[1]}.${octets[2]}"
            for (host in 1..254) {
                val ip = "$prefix.$host"
                if (ip !in selfIps && EndpointPolicy.isPrivateRfc1918Ipv4(ip)) {
                    candidateIps.add(ip)
                }
            }
        }
        if (candidateIps.isEmpty()) return@coroutineScope emptyList()

        val semaphore = Semaphore(32)
        candidateIps.map { ip ->
            async {
                semaphore.withPermit {
                    ensureActive()
                    val ep = (EndpointPolicy.validate("http://$ip:$httpPort") as? EndpointValidationResult.Valid)
                        ?.endpoint ?: return@withPermit null
                    apiClient.checkHealth(ep, speed = ProbeSpeed.SUBNET_SCAN).getOrNull()?.let { health ->
                        DiscoveredLanServer(
                            endpoint = health.endpoint,
                            version = health.version,
                            authRequired = health.authRequired,
                            latencyMs = health.latencyMs,
                            via = LanDiscoveryVia.SUBNET_UNICAST,
                        )
                    }
                }
            }
        }.awaitAll()
            .filterNotNull()
            .distinctBy { it.endpoint.origin }
            .sortedBy { it.endpoint.origin }
            .take(16)
    }

    private fun collectBroadcastTargets(subnets: List<PhysicalIpv4Subnet>): List<InetAddress> {
        val seen = linkedSetOf<String>()
        val out = mutableListOf<InetAddress>()

        fun addIp(ip: String?) {
            if (!ip.isNullOrBlank() && seen.add(ip)) {
                try {
                    out.add(InetAddress.getByName(ip))
                } catch (_: Exception) {
                }
            }
        }

        for (sub in subnets) {
            addIp(sub.broadcastIp)
        }
        addIp("255.255.255.255")
        return out
    }
}
