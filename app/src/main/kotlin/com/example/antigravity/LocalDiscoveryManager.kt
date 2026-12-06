package com.example.antigravity

import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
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
    val isOfficialBridge: Boolean
)

/**
 * High-speed local endpoint discovery supporting:
 * 1. USB / ADB Reverse Tunnel (`http://127.0.0.1:8765`)
 * 2. Local LAN (`192.168.x.x`) & WireGuard / Tailscale / ZeroTier (`10.x.x.x`, `100.x.x.x`) `/24` subnet scan
 * 3. Custom saved local host/port fast probe
 */
object LocalDiscoveryManager {

    const val DEFAULT_BRIDGE_PORT = 8765
    private const val TCP_CONNECT_TIMEOUT_MS = 220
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
            if (a == 100 && b in 64..127) return true // Tailscale / CGNAT / WireGuard
        }
        return false
    }

    /**
     * Quick check used by Auto Mode: checks USB `127.0.0.1:8765` first, then configured local URL.
     */
    fun probePreferredLocalUrl(savedLocalUrl: String?): DiscoveredEndpoint? {
        // 1. Check USB / ADB reverse tunnel first (<5ms if plugged in)
        probeHttpEndpoint("http://127.0.0.1:$DEFAULT_BRIDGE_PORT", isUsb = true)?.let { return it }

        // 2. Check saved local LAN/VPN URL if configured
        val normalized = savedLocalUrl?.trim()?.removeSuffix("/")
        if (!normalized.isNullOrBlank() &&
            !normalized.contains("127.0.0.1:$DEFAULT_BRIDGE_PORT")
        ) {
            probeHttpEndpoint(normalized, isUsb = normalized.contains("127.0.0.1") || normalized.contains("localhost"))
                ?.let { return it }
        }
        return null
    }

    /**
     * Scans USB loopback + active Wi-Fi / VPN / WireGuard `/24` subnets for PC Bridge or custom port.
     */
    fun scanAllLocalEndpoints(customLocalUrl: String?): List<DiscoveredEndpoint> {
        val results = Collections.synchronizedList(ArrayList<DiscoveredEndpoint>())
        val candidateUrls = LinkedHashSet<String>()

        // Always test USB ADB tunnel first
        candidateUrls.add("http://127.0.0.1:$DEFAULT_BRIDGE_PORT")

        // Include custom port if user typed one in local URL field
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

        val prefixes = getActivePrivateSubnetPrefixes()
        val portsToScan = linkedSetOf(DEFAULT_BRIDGE_PORT).apply { add(customPort) }

        val pool = Executors.newFixedThreadPool(48)
        try {
            val tasks = ArrayList<Callable<Unit>>()

            // Direct candidates
            for (url in candidateUrls) {
                tasks.add(Callable {
                    val isUsb = url.contains("127.0.0.1") || url.contains("localhost")
                    probeHttpEndpoint(url, isUsb)?.let { results.add(it) }
                    Unit
                })
            }

            // /24 subnet sweep across active LAN / VPN interfaces (up to 3 subnets)
            for (prefix in prefixes.take(3)) {
                for (port in portsToScan) {
                    for (hostOctet in 1..254) {
                        val ip = "$prefix.$hostOctet"
                        val url = "http://$ip:$port"
                        if (candidateUrls.contains(url)) continue
                        tasks.add(Callable {
                            if (isTcpPortOpen(ip, port, TCP_CONNECT_TIMEOUT_MS)) {
                                probeHttpEndpoint(url, isUsb = false)?.let { results.add(it) }
                            }
                            Unit
                        })
                    }
                }
            }

            pool.invokeAll(tasks, 3500L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            pool.shutdownNow()
        }

        return results
            .distinctBy { it.url.lowercase() }
            .sortedWith(
                compareByDescending<DiscoveredEndpoint> { it.isUsbLoopback }
                    .thenByDescending { it.isOfficialBridge }
                    .thenBy { it.rttMs }
            )
    }

    private fun isTcpPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun probeHttpEndpoint(baseUrl: String, isUsb: Boolean): DiscoveredEndpoint? {
        var conn: HttpURLConnection? = null
        try {
            val t0 = SystemClock.elapsedRealtime()
            val pingUrl = URL("$baseUrl/api/ping")
            conn = (pingUrl.openConnection() as HttpURLConnection).apply {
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
                    val tag = if (isUsb) "🔌 USB 极速直连 ($hostname)" else "🖥️ 局域网/组网 ($hostname)"
                    return DiscoveredEndpoint(
                        url = baseUrl,
                        label = "$tag · ${rtt}ms",
                        rttMs = rtt,
                        isUsbLoopback = isUsb,
                        isOfficialBridge = true
                    )
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {}
        }

        // Fallback check: generic local HTTP web service (e.g. code-server / custom web UI)
        var fallbackConn: HttpURLConnection? = null
        return try {
            val t0 = SystemClock.elapsedRealtime()
            fallbackConn = (URL(baseUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = HTTP_PING_TIMEOUT_MS
                readTimeout = HTTP_PING_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
            }
            val code = fallbackConn.responseCode
            val rtt = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            if (code in 200..499) {
                val tag = if (isUsb) "🔌 USB 本地服务" else "🌐 内网 Web 服务"
                DiscoveredEndpoint(
                    url = baseUrl,
                    label = "$tag ($baseUrl) · ${rtt}ms",
                    rttMs = rtt,
                    isUsbLoopback = isUsb,
                    isOfficialBridge = false
                )
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                fallbackConn?.disconnect()
            } catch (_: Exception) {}
        }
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
