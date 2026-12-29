package com.fy1ng.fy1otp.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

data class PhysicalIpv4Subnet(
    val localIp: String,
    val prefixLength: Int,
    val broadcastIp: String? = null,
)

internal class PhysicalIpv6Prefix(
    val addressBytes: ByteArray,
    val prefixLength: Int,
)

internal class PhysicalLanCandidate<T>(
    val handle: T,
    val isEthernet: Boolean,
    val hasDefaultIpv4Route: Boolean,
    val subnets: List<PhysicalIpv4Subnet>,
    val hasDefaultIpv6Route: Boolean = false,
    val ipv6UlaPrefixes: List<PhysicalIpv6Prefix> = emptyList(),
    val matchesExplicitIpv6Route: (Inet6Address) -> Boolean = { false },
)

/**
 * Abstraction over Android ConnectivityManager multi-network APIs so JVM unit tests
 * can deterministically test proxy-bypass, physical-NIC socket binding, EPERM fallback,
 * and VPN route-capture diagnostics without Robolectric mocks.
 */
interface LanNetworkProvider {
    fun selectPhysicalLanSocketFactory(targetHost: String): SocketFactory?
    fun openDiscoveryUdpSockets(): List<DatagramSocket>
    fun activePhysicalIpv4Subnets(): List<PhysicalIpv4Subnet>
    fun diagnoseLanReachabilityBlock(targetHost: String): String?
    fun hasLocalSystemHttpProxy(): Boolean
}

object NoOpLanNetworkProvider : LanNetworkProvider {
    override fun selectPhysicalLanSocketFactory(targetHost: String): SocketFactory? = null

    override fun openDiscoveryUdpSockets(): List<DatagramSocket> =
        listOf(DatagramSocket().apply { broadcast = true })

    override fun activePhysicalIpv4Subnets(): List<PhysicalIpv4Subnet> =
        enumerateNonVirtualIpv4Subnets()

    override fun diagnoseLanReachabilityBlock(targetHost: String): String? = null

    override fun hasLocalSystemHttpProxy(): Boolean {
        val host = System.getProperty("http.proxyHost")?.trim().orEmpty()
        return host == "127.0.0.1" || host.equals("localhost", ignoreCase = true) || host == "::1"
    }
}

/**
 * SocketFactory wrapper around an Android physical [Network]'s platform `socketFactory` that
 * always returns a genuine platform [java.net.Socket] (preserving OkHttp `Call.cancel()` and
 * real file descriptors) and falls back cleanly to [SocketFactory.getDefault] if the active VPN
 * forbids explicit network binding (`EPERM`).
 */
internal class SafePhysicalNetworkSocketFactory(
    private val delegate: SocketFactory,
    private val onBindRejected: () -> Unit = {},
) : SocketFactory() {

    private fun fallbackOrCreate(block: () -> Socket): Socket {
        return try {
            block()
        } catch (_: IOException) {
            onBindRejected()
            SocketFactory.getDefault().createSocket()
        } catch (_: SecurityException) {
            onBindRejected()
            SocketFactory.getDefault().createSocket()
        }
    }

    override fun createSocket(): Socket = fallbackOrCreate { delegate.createSocket() }

    override fun createSocket(host: String?, port: Int): Socket =
        fallbackOrCreate { delegate.createSocket(host, port) }

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = fallbackOrCreate { delegate.createSocket(host, port, localHost, localPort) }

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        fallbackOrCreate { delegate.createSocket(host, port) }

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = fallbackOrCreate { delegate.createSocket(address, port, localAddress, localPort) }
}

/**
 * Live callback-driven multi-network tracker (zero deprecated `allNetworks` calls!)
 * tracking physical Wi-Fi/Ethernet and active VPN `NetworkCapabilities` + `LinkProperties` continuously.
 */
class AndroidLanNetworkProvider(
    context: Context,
) : LanNetworkProvider {

    private val appContext = context.applicationContext

    private data class TrackedNetworkSnapshot(
        val network: Network,
        val capabilities: NetworkCapabilities? = null,
        val linkProperties: LinkProperties? = null,
    )

    private val trackedNetworks = ConcurrentHashMap<Network, TrackedNetworkSnapshot>()

    @Volatile
    private var lastBindRejectedAtMs: Long = 0L

    init {
        registerLiveNetworkTracker()
    }

    private fun connectivityManager(): ConnectivityManager? =
        appContext.getSystemService(ConnectivityManager::class.java)

    private fun registerLiveNetworkTracker() {
        val cm = connectivityManager() ?: return
        // Seed active network immediately before first asynchronous callback delivery.
        try {
            cm.activeNetwork?.let { active ->
                trackedNetworks[active] = TrackedNetworkSnapshot(
                    network = active,
                    capabilities = cm.getNetworkCapabilities(active),
                    linkProperties = cm.getLinkProperties(active),
                )
            }
        } catch (_: Exception) {
        }

        val req = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        try {
            cm.registerNetworkCallback(
                req,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val caps = try {
                            cm.getNetworkCapabilities(network)
                        } catch (_: Exception) {
                            null
                        }
                        val lp = try {
                            cm.getLinkProperties(network)
                        } catch (_: Exception) {
                            null
                        }
                        trackedNetworks[network] = TrackedNetworkSnapshot(network, caps, lp)
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities,
                    ) {
                        trackedNetworks.compute(network) { _, prev ->
                            val lp = prev?.linkProperties ?: try {
                                cm.getLinkProperties(network)
                            } catch (_: Exception) {
                                null
                            }
                            TrackedNetworkSnapshot(network, networkCapabilities, lp)
                        }
                    }

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        linkProperties: LinkProperties,
                    ) {
                        trackedNetworks.compute(network) { _, prev ->
                            val caps = prev?.capabilities ?: try {
                                cm.getNetworkCapabilities(network)
                            } catch (_: Exception) {
                                null
                            }
                            TrackedNetworkSnapshot(network, caps, linkProperties)
                        }
                    }

                    override fun onLost(network: Network) {
                        trackedNetworks.remove(network)
                    }
                }
            )
        } catch (_: Exception) {
        }
    }

    private fun currentSnapshots(): Collection<TrackedNetworkSnapshot> {
        val cm = connectivityManager()
        if (trackedNetworks.isEmpty() && cm != null) {
            try {
                cm.activeNetwork?.let { active ->
                    trackedNetworks.putIfAbsent(
                        active,
                        TrackedNetworkSnapshot(
                            network = active,
                            capabilities = cm.getNetworkCapabilities(active),
                            linkProperties = cm.getLinkProperties(active),
                        )
                    )
                }
            } catch (_: Exception) {
            }
        }
        return trackedNetworks.values
    }

    private fun findPhysicalNetworks(): List<PhysicalLanCandidate<Network>> {
        val out = mutableListOf<PhysicalLanCandidate<Network>>()
        for (snap in currentSnapshots()) {
            val caps = snap.capabilities ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue

            val isEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            if (!isEth && !isWifi) continue

            val lp = snap.linkProperties
            val ifaceName = lp?.interfaceName?.lowercase().orEmpty()
            if (ifaceName.isNotEmpty() && isVirtualInterfaceName(ifaceName)) continue

            val subnets = mutableListOf<PhysicalIpv4Subnet>()
            val ipv6Prefixes = mutableListOf<PhysicalIpv6Prefix>()
            if (lp != null) {
                for (la in lp.linkAddresses) {
                    when (val addr = la.address) {
                        is Inet4Address -> {
                            val ipStr = addr.hostAddress ?: continue
                            if (!EndpointPolicy.isPrivateRfc1918Ipv4(ipStr)) continue
                            val prefix = la.prefixLength.coerceIn(8, 32)
                            subnets.add(
                                PhysicalIpv4Subnet(
                                    localIp = ipStr,
                                    prefixLength = prefix,
                                    broadcastIp = computeIpv4Broadcast(ipStr, prefix),
                                )
                            )
                        }
                        is Inet6Address -> {
                            val raw = addr.address ?: continue
                            if (raw.size == 16 && ((raw[0].toInt() and 0xFE) == 0xFC)) {
                                ipv6Prefixes.add(
                                    PhysicalIpv6Prefix(
                                        addressBytes = raw,
                                        prefixLength = la.prefixLength.coerceIn(7, 128),
                                    )
                                )
                            }
                        }
                    }
                }
            }
            val hasDefV4 = lp?.routes?.any { r ->
                r.isDefaultRoute && (r.destination.address is Inet4Address || r.gateway is Inet4Address)
            } == true
            val hasDefV6 = lp?.routes?.any { r ->
                r.isDefaultRoute && (r.destination.address is Inet6Address || r.gateway is Inet6Address)
            } == true

            out.add(
                PhysicalLanCandidate(
                    handle = snap.network,
                    isEthernet = isEth,
                    hasDefaultIpv4Route = hasDefV4,
                    subnets = subnets,
                    hasDefaultIpv6Route = hasDefV6,
                    ipv6UlaPrefixes = ipv6Prefixes,
                    matchesExplicitIpv6Route = { targetV6 ->
                        lp?.routes?.any { route ->
                            !route.isDefaultRoute && try {
                                route.matches(targetV6)
                            } catch (_: Exception) {
                                false
                            }
                        } == true
                    },
                )
            )
        }
        return out.sortedWith(
            compareByDescending<PhysicalLanCandidate<Network>> { it.isEthernet }
                .thenByDescending { it.subnets.isNotEmpty() || it.ipv6UlaPrefixes.isNotEmpty() }
        )
    }

    private fun hasActiveVpn(): Boolean {
        for (snap in currentSnapshots()) {
            val caps = snap.capabilities ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                return true
            }
        }
        return false
    }

    override fun selectPhysicalLanSocketFactory(targetHost: String): SocketFactory? {
        val selected = selectPhysicalLanCandidate(
            targetHost = targetHost,
            candidates = findPhysicalNetworks(),
            hasActiveVpn = hasActiveVpn(),
        ) ?: return null
        return SafePhysicalNetworkSocketFactory(selected.socketFactory) {
            lastBindRejectedAtMs = System.currentTimeMillis()
        }
    }

    override fun openDiscoveryUdpSockets(): List<DatagramSocket> {
        val sockets = mutableListOf<DatagramSocket>()
        for (cand in findPhysicalNetworks()) {
            var ds: DatagramSocket? = null
            try {
                ds = DatagramSocket()
                ds.broadcast = true
                cand.handle.bindSocket(ds)
                sockets.add(ds)
            } catch (_: Exception) {
                lastBindRejectedAtMs = System.currentTimeMillis()
                try {
                    ds?.close()
                } catch (_: Exception) {
                }
            }
        }
        try {
            sockets.add(DatagramSocket().apply { broadcast = true })
        } catch (_: Exception) {
        }
        return sockets
    }

    override fun activePhysicalIpv4Subnets(): List<PhysicalIpv4Subnet> {
        val seen = linkedMapOf<String, PhysicalIpv4Subnet>()
        for (cand in findPhysicalNetworks()) {
            for (sub in cand.subnets) {
                seen.putIfAbsent(sub.localIp, sub)
            }
        }
        for (sub in enumerateNonVirtualIpv4Subnets()) {
            seen.putIfAbsent(sub.localIp, sub)
        }
        return seen.values.toList()
    }

    override fun diagnoseLanReachabilityBlock(targetHost: String): String? {
        val bareHost = targetHost.trim().removeSurrounding("[", "]")
        if (!EndpointPolicy.isPrivateLanLiteral(bareHost)) return null
        val targetAddr = try {
            InetAddress.getByName(bareHost)
        } catch (_: Exception) {
            return null
        }

        var vpnCapturesTarget = false
        for (snap in currentSnapshots()) {
            val caps = snap.capabilities ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                continue
            }
            val lp = snap.linkProperties ?: continue
            val matchesRoute = lp.routes.any { route ->
                try {
                    route.matches(targetAddr)
                } catch (_: Exception) {
                    route.isDefaultRoute
                }
            }
            if (matchesRoute) {
                vpnCapturesTarget = true
                break
            }
        }

        val recentBindRejected = (System.currentTimeMillis() - lastBindRejectedAtMs) in 0..15_000L
        if (vpnCapturesTarget || recentBindRejected) {
            return "连接局域网服务失败. 检测到手机当前开启了 VPN/代理软件且可能接管了局域网路由: 请确认电脑端已开启「局域网接入」并放行防火墙, 同时在手机代理软件中开启「绕过私有网络/局域网」或将 Fy1OTP 加入分应用绕过"
        }
        return null
    }

    override fun hasLocalSystemHttpProxy(): Boolean {
        val cm = connectivityManager()
        val proxyHost = try {
            cm?.defaultProxy?.host?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }.ifEmpty {
            System.getProperty("http.proxyHost")?.trim().orEmpty()
        }
        return proxyHost == "127.0.0.1" || proxyHost.equals("localhost", ignoreCase = true) || proxyHost == "::1"
    }
}

internal fun isVirtualInterfaceName(lowName: String): Boolean {
    return virtualInterfaceKeywords.any { lowName.contains(it) }
}

private val virtualInterfaceKeywords = listOf(
    "tun", "tap", "wg", "tailscale", "zerotier", "clash", "flclash", "mihomo", "sing-box",
    "docker", "veth", "br-", "rmnet", "ccmni", "dummy", "lo", "ppp", "ipsec", "v4-rmnet"
)

internal fun enumerateNonVirtualIpv4Subnets(): List<PhysicalIpv4Subnet> {
    val out = mutableListOf<PhysicalIpv4Subnet>()
    val seen = HashSet<String>()
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        while (interfaces != null && interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val lowName = iface.name.lowercase()
            if (isVirtualInterfaceName(lowName)) continue

            for (ia in iface.interfaceAddresses) {
                val addr = ia.address as? Inet4Address ?: continue
                val ipStr = addr.hostAddress ?: continue
                if (!EndpointPolicy.isPrivateRfc1918Ipv4(ipStr)) continue
                if (!seen.add(ipStr)) continue
                val prefix = ia.networkPrefixLength.toInt().coerceIn(8, 32)
                val bcast = (ia.broadcast as? Inet4Address)?.hostAddress
                    ?: computeIpv4Broadcast(ipStr, prefix)
                out.add(
                    PhysicalIpv4Subnet(
                        localIp = ipStr,
                        prefixLength = prefix,
                        broadcastIp = bcast,
                    )
                )
            }
        }
    } catch (_: Exception) {
    }
    return out
}

internal fun ipv4ToInt(ip: String): Int? {
    val octs = EndpointPolicy.parseIpv4Octets(ip) ?: return null
    return ((octs[0] and 0xFF) shl 24) or
        ((octs[1] and 0xFF) shl 16) or
        ((octs[2] and 0xFF) shl 8) or
        (octs[3] and 0xFF)
}

internal fun ipv4PrefixMask(prefixLength: Int): Int {
    val p = prefixLength.coerceIn(0, 32)
    return if (p == 0) 0 else (-1 shl (32 - p))
}

internal fun ipv4InSubnet(targetInt: Int, subnetIp: String, prefixLength: Int): Boolean {
    val subInt = ipv4ToInt(subnetIp) ?: return false
    val mask = ipv4PrefixMask(prefixLength)
    return (targetInt and mask) == (subInt and mask)
}

internal fun computeIpv4Broadcast(ip: String, prefixLength: Int): String? {
    if (prefixLength !in 8..30) return null
    val addrInt = ipv4ToInt(ip) ?: return null
    val mask = ipv4PrefixMask(prefixLength)
    val bcast = addrInt or mask.inv()
    return "${(bcast ushr 24) and 0xFF}.${(bcast ushr 16) and 0xFF}.${(bcast ushr 8) and 0xFF}.${bcast and 0xFF}"
}

internal fun parseIpv6UlaAddress(host: String): Inet6Address? {
    val bare = host.trim().removeSurrounding("[", "]")
    if (!bare.contains(':') || !EndpointPolicy.isPrivateLanLiteral(bare)) return null
    return try {
        val parsed = InetAddress.getByName(bare) as? Inet6Address ?: return null
        val bytes = parsed.address
        if (bytes != null && bytes.size == 16 && ((bytes[0].toInt() and 0xFE) == 0xFC)) parsed else null
    } catch (_: Exception) {
        null
    }
}

internal fun ipv6InPrefix(targetBytes: ByteArray, prefixBytes: ByteArray, prefixLength: Int): Boolean {
    if (targetBytes.size != 16 || prefixBytes.size != 16) return false
    val bits = prefixLength.coerceIn(0, 128)
    val fullBytes = bits / 8
    for (i in 0 until fullBytes) {
        if (targetBytes[i] != prefixBytes[i]) return false
    }
    val remBits = bits % 8
    if (remBits > 0) {
        val mask = (0xFF shl (8 - remBits)) and 0xFF
        if ((targetBytes[fullBytes].toInt() and mask) != (prefixBytes[fullBytes].toInt() and mask)) {
            return false
        }
    }
    return true
}

internal fun <T> selectPhysicalLanCandidate(
    targetHost: String,
    candidates: List<PhysicalLanCandidate<T>>,
    hasActiveVpn: Boolean,
): T? {
    if (candidates.isEmpty()) return null
    val bareHost = targetHost.trim().removeSurrounding("[", "]")

    val targetV4 = ipv4ToInt(bareHost)
    if (targetV4 != null) {
        val sameSubnet = candidates.firstOrNull { cand ->
            cand.subnets.any { sub -> ipv4InSubnet(targetV4, sub.localIp, sub.prefixLength) }
        }
        if (sameSubnet != null) return sameSubnet.handle

        if (!hasActiveVpn) {
            val routedPhysical = candidates.firstOrNull { it.hasDefaultIpv4Route && it.subnets.isNotEmpty() }
            if (routedPhysical != null) return routedPhysical.handle
        }
        return null
    }

    val targetV6 = parseIpv6UlaAddress(bareHost) ?: return null
    val targetBytes = targetV6.address
    val sameV6 = candidates.firstOrNull { cand ->
        cand.ipv6UlaPrefixes.any { pfx -> ipv6InPrefix(targetBytes, pfx.addressBytes, pfx.prefixLength) } ||
            cand.matchesExplicitIpv6Route(targetV6)
    }
    if (sameV6 != null) return sameV6.handle

    if (!hasActiveVpn) {
        val routedV6 = candidates.firstOrNull { it.hasDefaultIpv6Route && it.ipv6UlaPrefixes.isNotEmpty() }
            ?: candidates.firstOrNull { it.ipv6UlaPrefixes.isNotEmpty() }
        if (routedV6 != null) return routedV6.handle
    }
    return null
}
