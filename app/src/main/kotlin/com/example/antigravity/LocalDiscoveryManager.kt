package com.example.antigravity

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class DiscoveredEndpoint(
    val url: String,
    val label: String,
    val rttMs: Long,
    val isUsbLoopback: Boolean,
    val isOfficialBridge: Boolean,
    val blockedByVpnTun: Boolean = false
)

/**
 * High-speed local endpoint discovery & channel diagnostics:
 * 1. USB / ADB Reverse Tunnel (`http://127.0.0.1:8765`, <1ms)
 * 2. UDP Broadcast Beacon (`255.255.255.255:8766` + subnet broadcast, <15ms discovery!)
 * 3. Physical Wi-Fi `Network` socket binding to detect when a phone VPN (Clash/v2ray Global TUN)
 *    is hijacking private LAN IPs (`192.168.x.x` / `10.x.x.x`)!
 * 4. `/24` fallback TCP subnet sweep with `Proxy.NO_PROXY`.
 */
object LocalDiscoveryManager {

    const val DEFAULT_BRIDGE_PORT = 8765
    private const val DISCOVERY_UDP_PORT = 8766
    private const val TCP_CONNECT_TIMEOUT_MS = 200
    private const val HTTP_PING_TIMEOUT_MS = 450

    fun isPrivateOrLocalHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase() ?: return false
        if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h.endsWith(".local")) {
            return true
        }
        val parts = h.split(".")
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            if (a == 10 || a == 127) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
            if (a == 100 && b in 64..127) return true
        }
        return false
    }

    fun classifyChannelStreet(url: String?): String {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) return "未知街道"
        return try {
            val parsed = URL(u)
            val host = parsed.host.lowercase()
            when {
                host == "127.0.0.1" || host == "localhost" -> "🔌 USB数据线直连 ($host:${parsed.port.takeIf { it > 0 } ?: 80})"
                host.startsWith("192.168.") || (host.startsWith("172.") && isPrivateOrLocalHost(host)) ->
                    "🖥️ 局域网Wi-Fi直连 ($host)"
                host.startsWith("10.") || host.startsWith("100.") ->
                    "🛡️ 异地组网直连 ($host)"
                host.contains("antigravity.google.com") ->
                    "☁️ 谷歌美国云端中转"
                else -> "🌐 外部网络 ($host)"
            }
        } catch (_: Exception) {
            "🌐 自定义地址"
        }
    }

    private fun findPhysicalWifiOrLanNetwork(context: Context): Network? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Quick check used by Auto Mode & Live HUD Capsule:
     * Checks USB `127.0.0.1:8765` -> Saved Local URL -> Instant UDP LAN Broadcast (`8766`).
     */
    fun probePreferredLocalUrl(context: Context, savedLocalUrl: String?): DiscoveredEndpoint? {
        // 1. USB ADB reverse tunnel (<2ms)
        probeHttpEndpoint(context, "http://127.0.0.1:$DEFAULT_BRIDGE_PORT", isUsb = true)?.let { return it }

        // 2. Saved local URL
        val normalized = savedLocalUrl?.trim()?.removeSuffix("/")
        if (!normalized.isNullOrBlank() && !normalized.contains("127.0.0.1:$DEFAULT_BRIDGE_PORT")) {
            val isUsb = normalized.contains("127.0.0.1") || normalized.contains("localhost")
            probeHttpEndpoint(context, normalized, isUsb = isUsb)?.let { return it }
        }

        // 3. Fast 180ms UDP broadcast discovery on LAN
        val udpHits = discoverViaUdpBroadcast(context, timeoutMs = 180)
        for (candidateUrl in udpHits) {
            probeHttpEndpoint(context, candidateUrl, isUsb = false)?.let { return it }
        }
        return null
    }

    /**
     * Full scan: USB + UDP Broadcast + `/24` multi-subnet TCP sweep + VPN-hijack diagnostics.
     */
    fun scanAllLocalEndpoints(context: Context, customLocalUrl: String?): List<DiscoveredEndpoint> {
        val results = Collections.synchronizedList(ArrayList<DiscoveredEndpoint>())
        val candidateUrls = LinkedHashSet<String>()

        candidateUrls.add("http://127.0.0.1:$DEFAULT_BRIDGE_PORT")

        var customPort = DEFAULT_BRIDGE_PORT
        customLocalUrl?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
            val withScheme = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
            candidateUrls.add(withScheme.removeSuffix("/"))
            try {
                val u = URL(withScheme)
                if (u.port in 1..65535) {
                    customPort = u.port
                    candidateUrls.add("http://127.0.0.1:$customPort")
                }
            } catch (_: Exception) {}
        }

        // Fast UDP broadcast discovery first
        candidateUrls.addAll(discoverViaUdpBroadcast(context, timeoutMs = 260))

        val prefixes = getActivePrivateSubnetPrefixes()
        val portsToScan = linkedSetOf(DEFAULT_BRIDGE_PORT).apply { add(customPort) }
        val wifiNet = findPhysicalWifiOrLanNetwork(context)

        val pool = Executors.newFixedThreadPool(48)
        try {
            val tasks = ArrayList<Callable<Unit>>()

            for (url in candidateUrls) {
                tasks.add(Callable {
                    val isUsb = url.contains("127.0.0.1") || url.contains("localhost")
                    probeHttpEndpoint(context, url, isUsb)?.let { results.add(it) }
                    Unit
                })
            }

            for (prefix in prefixes.take(3)) {
                for (port in portsToScan) {
                    for (hostOctet in 1..254) {
                        val ip = "$prefix.$hostOctet"
                        val url = "http://$ip:$port"
                        if (candidateUrls.contains(url)) continue
                        tasks.add(Callable {
                            if (isTcpPortOpen(ip, port, TCP_CONNECT_TIMEOUT_MS, wifiNet)) {
                                probeHttpEndpoint(context, url, isUsb = false)?.let { results.add(it) }
                            }
                            Unit
                        })
                    }
                }
            }

            pool.invokeAll(tasks, 3200L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            pool.shutdownNow()
        }

        return results
            .distinctBy { it.url.lowercase() }
            .sortedWith(
                compareByDescending<DiscoveredEndpoint> { it.isUsbLoopback }
                    .thenByDescending { it.isOfficialBridge }
                    .thenBy { it.blockedByVpnTun }
                    .thenBy { it.rttMs }
            )
    }

    fun discoverViaUdpQuick(context: Context, timeoutMs: Int = 180): List<String> {
        return discoverViaUdpBroadcast(context, timeoutMs)
    }

    private fun discoverViaUdpBroadcast(context: Context, timeoutMs: Int): List<String> {
        val discoveredUrls = LinkedHashSet<String>()
        val wifiNet = findPhysicalWifiOrLanNetwork(context)
        val targets = LinkedHashSet<String>().apply {
            add("255.255.255.255")
            for (prefix in getActivePrivateSubnetPrefixes()) {
                add("$prefix.255")
            }
        }

        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.broadcast = true
            sock.soTimeout = timeoutMs
            try {
                wifiNet?.bindSocket(sock)
            } catch (_: Exception) {}

            val payload = "AGY_DISCOVER".toByteArray(Charsets.UTF_8)
            for (bcast in targets) {
                try {
                    val pkt = DatagramPacket(
                        payload,
                        payload.size,
                        InetAddress.getByName(bcast),
                        DISCOVERY_UDP_PORT
                    )
                    sock.send(pkt)
                } catch (_: Exception) {}
            }

            val buf = ByteArray(2048)
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline) {
                val recv = DatagramPacket(buf, buf.size)
                sock.receive(recv)
                val senderIp = recv.address?.hostAddress
                val text = String(recv.data, 0, recv.length, Charsets.UTF_8)
                val json = JSONObject(text)
                val port = json.optInt("port", DEFAULT_BRIDGE_PORT)
                if (!senderIp.isNullOrBlank()) {
                    discoveredUrls.add("http://$senderIp:$port")
                }
                val ipsArr = json.optJSONArray("ips")
                if (ipsArr != null) {
                    for (i in 0 until ipsArr.length()) {
                        val ip = ipsArr.optString(i)
                        if (ip.isNotBlank()) {
                            discoveredUrls.add("http://$ip:$port")
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {}
        }
        return discoveredUrls.toList()
    }

    private fun isTcpPortOpen(ip: String, port: Int, timeoutMs: Int, wifiNet: Network?): Boolean {
        try {
            Socket(Proxy.NO_PROXY).use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                return true
            }
        } catch (_: Exception) {}

        if (wifiNet != null) {
            try {
                wifiNet.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(ip, port), timeoutMs)
                    return true
                }
            } catch (_: Exception) {}
        }
        return false
    }

    private fun probeHttpEndpoint(context: Context, baseUrl: String, isUsb: Boolean): DiscoveredEndpoint? {
        // 1. Try via default app route (Proxy.NO_PROXY) — this is the route WebView will actually use
        probeSingleRoute(baseUrl, isUsb, network = null, blockedByVpn = false)?.let { return it }

        // 2. If default route failed for a LAN IP, test directly over physical Wi-Fi interface!
        // If Wi-Fi succeeds while default route failed, the user's VPN (Clash/v2ray) is hijacking LAN IPs!
        if (!isUsb) {
            val wifiNet = findPhysicalWifiOrLanNetwork(context)
            if (wifiNet != null) {
                probeSingleRoute(baseUrl, isUsb = false, network = wifiNet, blockedByVpn = true)?.let { return it }
            }
        }
        return null
    }

    private fun probeSingleRoute(
        baseUrl: String,
        isUsb: Boolean,
        network: Network?,
        blockedByVpn: Boolean
    ): DiscoveredEndpoint? {
        var conn: HttpURLConnection? = null
        try {
            val t0 = SystemClock.elapsedRealtime()
            val pingUrl = URL("$baseUrl/api/ping")
            conn = ((network?.openConnection(pingUrl, Proxy.NO_PROXY)
                ?: pingUrl.openConnection(Proxy.NO_PROXY)) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = HTTP_PING_TIMEOUT_MS
                readTimeout = HTTP_PING_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
            }
            val code = conn.responseCode
            val rtt = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            if (code == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                if (body.contains("antigravity-local-bridge")) {
                    val json = JSONObject(body)
                    val hostname = json.optString("hostname", "PC")
                    val prefix = when {
                        blockedByVpn -> "⚠️ 已被手机梯子拦截局域网 ($hostname)"
                        isUsb -> "🔌 USB 极速直连 ($hostname)"
                        else -> "🖥️ 局域网/组网直连 ($hostname)"
                    }
                    return DiscoveredEndpoint(
                        url = baseUrl,
                        label = "$prefix · ${rtt}ms",
                        rttMs = rtt,
                        isUsbLoopback = isUsb,
                        isOfficialBridge = true,
                        blockedByVpnTun = blockedByVpn
                    )
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {}
        }
        return null
    }

    private fun getActivePrivateSubnetPrefixes(): List<String> {
        val prefixes = ArrayList<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isPrivateOrLocalHost(ip)) {
                            val prefix = ip.substringBeforeLast('.')
                            if (prefix.isNotEmpty() && !prefixes.contains(prefix)) {
                                prefixes.add(prefix)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        prefixes.sortBy { prefix ->
            when {
                prefix.startsWith("192.168.") -> 0
                prefix.startsWith("10.") -> 1
                prefix.startsWith("100.") -> 2
                else -> 3
            }
        }
        return prefixes
    }
}
