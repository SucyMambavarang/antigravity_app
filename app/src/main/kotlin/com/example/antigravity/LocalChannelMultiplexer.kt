package com.example.antigravity

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

enum class LinkKind {
    WIRED,
    WIRELESS,
    REMOTE_LAN,
    CLOUD,
    OFFLINE
}

data class LinkSnapshot(
    val kind: LinkKind,
    val endpointHost: String,
    val rttMs: Long?,
    val activeTunnels: Int = 0,
    val totalBytesForwarded: Long = 0L,
    val speedBps: Long = 0L
)

/**
 * Local loopback HTTP/HTTPS multiplexer (`127.0.0.1:<port>`) bound once to WebView via
 * `ProxyController`. Keeps the WebView 100% on the original `https://antigravity.google.com`
 * web interface while seamlessly switching underlying transport between:
 * 1. USB Wired (`127.0.0.1:8765` via `adb reverse`)
 * 2. Wi-Fi LAN (`192.168.x.x:8765` bound directly to physical `TRANSPORT_WIFI` `Network`)
 * 3. Group / VPN LAN (`10.x.x.x:8765`)
 * 4. Cloud Direct (phone default network)
 * with zero page reloads.
 */
object LocalChannelMultiplexer {

    private const val PC_BRIDGE_PORT = 8765
    private const val BUFFER_BYTES = 128 * 1024

    private val localBytesCounter = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var lastMeasureTimeMs = SystemClock.elapsedRealtime()
    @Volatile
    private var lastMeasureBytes = 0L
    @Volatile
    private var measuredAppSpeedBps = 0L

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var localRelayPort: Int = 0
        private set

    @Volatile
    var currentSnapshot: LinkSnapshot = LinkSnapshot(LinkKind.CLOUD, "", null)
        private set

    @Volatile
    private var activePcHost: String? = null

    @Volatile
    private var activeLinkKind: LinkKind = LinkKind.CLOUD

    @Volatile
    private var consecutiveLocalMisses: Int = 0

    private val acceptExecutor = Executors.newSingleThreadExecutor()
    private val workerPool = Executors.newCachedThreadPool()

    @Synchronized
    fun ensureStarted(context: Context) {
        if (serverSocket != null && localRelayPort > 0) return

        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("127.0.0.1", 0), 128)
            serverSocket = ss
            localRelayPort = ss.localPort

            acceptExecutor.execute {
                while (!ss.isClosed) {
                    try {
                        val client = ss.accept()
                        client.tcpNoDelay = true
                        workerPool.execute {
                            handleClientSocket(context.applicationContext, client)
                        }
                    } catch (_: Exception) {
                        if (ss.isClosed) break
                    }
                }
            }

            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                val proxyConfig = ProxyConfig.Builder()
                    .addProxyRule("http://127.0.0.1:$localRelayPort")
                    .addDirect()
                    .build()
                ProxyController.getInstance().setProxyOverride(
                    proxyConfig,
                    { r -> r.run() },
                    {}
                )
            }
        } catch (_: Exception) {}
    }

    /**
     * Probes USB -> Wi-Fi LAN (UDP discovery + saved IP) -> Cloud and updates active route seamlessly.
     */
    private data class BridgePingMetrics(
        val rttMs: Long,
        val activeTunnels: Int,
        val totalBytes: Long,
        val speedBps: Long
    )

    fun refreshLinkStateSync(context: Context, savedLanHostHint: String?): LinkSnapshot {
        val nowMs = SystemClock.elapsedRealtime()
        val curBytes = localBytesCounter.get()
        val dtMs = (nowMs - lastMeasureTimeMs).coerceAtLeast(1L)
        if (dtMs >= 900L) {
            measuredAppSpeedBps = ((curBytes - lastMeasureBytes).coerceAtLeast(0L) * 1000L) / dtMs
            lastMeasureTimeMs = nowMs
            lastMeasureBytes = curBytes
        }

        // 1. Check Wired USB (`127.0.0.1:8765`)
        probeBridgeSocket(null, "127.0.0.1", PC_BRIDGE_PORT, timeoutMs = 450)?.let { m ->
            consecutiveLocalMisses = 0
            activePcHost = "127.0.0.1"
            activeLinkKind = LinkKind.WIRED
            val bestSpeed = maxOf(m.speedBps, measuredAppSpeedBps)
            val bestTotal = maxOf(m.totalBytes, curBytes)
            return LinkSnapshot(LinkKind.WIRED, "127.0.0.1", m.rttMs, m.activeTunnels, bestTotal, bestSpeed)
                .also { currentSnapshot = it }
        }

        // 2. Fast-path: if already bound to a Wi-Fi / LAN PC host, probe it directly with 1200ms timeout
        //    and require 3 consecutive misses before dropping (eliminates Wi-Fi jitter flickering!)
        val currentHost = activePcHost
        val wifiNet = findPhysicalWifiNetwork(context)
        if (!currentHost.isNullOrBlank() && currentHost != "127.0.0.1") {
            val netForHost = if (currentHost.startsWith("192.168.") || currentHost.startsWith("172.")) wifiNet else null
            val m = probeBridgeSocket(netForHost, currentHost, PC_BRIDGE_PORT, timeoutMs = 1200)
                ?: probeBridgeSocket(null, currentHost, PC_BRIDGE_PORT, timeoutMs = 1200)
            if (m != null) {
                consecutiveLocalMisses = 0
                val kind = if (currentHost.startsWith("192.168.") || currentHost.startsWith("172.")) {
                    LinkKind.WIRELESS
                } else {
                    LinkKind.REMOTE_LAN
                }
                activeLinkKind = kind
                val bestSpeed = maxOf(m.speedBps, measuredAppSpeedBps)
                val bestTotal = maxOf(m.totalBytes, curBytes)
                return LinkSnapshot(kind, currentHost, m.rttMs, m.activeTunnels, bestTotal, bestSpeed)
                    .also { currentSnapshot = it }
            }
            consecutiveLocalMisses++
            if (consecutiveLocalMisses < 3) {
                return currentSnapshot
            }
        }

        // 3. Full discovery (only when not currently locked onto a live LAN host)
        val candidateHosts = LinkedHashSet<String>()
        savedLanHostHint?.let { hint ->
            extractHostOnly(hint)?.takeIf { it != "127.0.0.1" && it != "localhost" }?.let {
                candidateHosts.add(it)
            }
        }
        for (url in LocalDiscoveryManager.discoverViaUdpQuick(context, timeoutMs = 220)) {
            extractHostOnly(url)?.let { candidateHosts.add(it) }
        }

        for (host in candidateHosts) {
            val netForHost = if (host.startsWith("192.168.") || host.startsWith("172.")) wifiNet else null
            val m = probeBridgeSocket(netForHost, host, PC_BRIDGE_PORT, timeoutMs = 1000)
                ?: probeBridgeSocket(null, host, PC_BRIDGE_PORT, timeoutMs = 1000)
            if (m != null) {
                consecutiveLocalMisses = 0
                val kind = if (host.startsWith("192.168.") || host.startsWith("172.")) {
                    LinkKind.WIRELESS
                } else {
                    LinkKind.REMOTE_LAN
                }
                activePcHost = host
                activeLinkKind = kind
                val bestSpeed = maxOf(m.speedBps, measuredAppSpeedBps)
                val bestTotal = maxOf(m.totalBytes, curBytes)
                return LinkSnapshot(kind, host, m.rttMs, m.activeTunnels, bestTotal, bestSpeed)
                    .also { currentSnapshot = it }
            }
        }

        // 4. Fallback to phone's own Cloud network
        activePcHost = null
        consecutiveLocalMisses = 0
        val online = isAnyNetworkOnline(context)
        activeLinkKind = if (online) LinkKind.CLOUD else LinkKind.OFFLINE
        return LinkSnapshot(activeLinkKind, "", null, 0, curBytes, measuredAppSpeedBps)
            .also { currentSnapshot = it }
    }

    private fun handleClientSocket(context: Context, client: Socket) {
        try {
            client.soTimeout = 12_000
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val headerBytes = readHttpHeaderBlock(clientIn) ?: run {
                client.close()
                return
            }
            client.soTimeout = 0

            // Try active PC bridge first (USB -> Wi-Fi LAN automatic instant failover!)
            val upstreamBridge = openAvailableBridgeSocket(context)
            if (upstreamBridge != null) {
                upstreamBridge.tcpNoDelay = true
                upstreamBridge.getOutputStream().write(headerBytes)
                upstreamBridge.getOutputStream().flush()
                spliceBidirectional(client, upstreamBridge)
                return
            }

            // Instant fallback: direct connection via phone's default network
            handleDirectFallback(client, clientOut, headerBytes)
        } catch (_: Exception) {
            try {
                client.close()
            } catch (_: Exception) {}
        }
    }

    private fun openAvailableBridgeSocket(context: Context): Socket? {
        val kind = activeLinkKind
        val host = activePcHost

        // 1. Try current active PC host
        if (host != null && (kind == LinkKind.WIRED || kind == LinkKind.WIRELESS || kind == LinkKind.REMOTE_LAN)) {
            openRawBridgeSocket(context, host, PC_BRIDGE_PORT, timeoutMs = 1500)?.let { return it }
        }

        // 2. If USB cable was just unplugged mid-session, immediately try saved/Wi-Fi LAN without dropping!
        val prefs = context.getSharedPreferences("antigravity_prefs", Context.MODE_PRIVATE)
        val savedHost = extractHostOnly(prefs.getString("local_bridge_target_url", "http://192.168.8.101:8765"))
        if (!savedHost.isNullOrBlank() && savedHost != host && savedHost != "127.0.0.1") {
            openRawBridgeSocket(context, savedHost, PC_BRIDGE_PORT, timeoutMs = 1500)?.let { sock ->
                activePcHost = savedHost
                activeLinkKind = if (savedHost.startsWith("192.168.")) LinkKind.WIRELESS else LinkKind.REMOTE_LAN
                currentSnapshot = LinkSnapshot(activeLinkKind, savedHost, 3L)
                return sock
            }
        }
        return null
    }

    private fun openRawBridgeSocket(context: Context, host: String, port: Int, timeoutMs: Int): Socket? {
        if (host == "127.0.0.1" || host == "localhost") {
            return try {
                Socket(Proxy.NO_PROXY).apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                }
            } catch (_: Exception) {
                null
            }
        }

        val wifiNet = findPhysicalWifiNetwork(context)
        if (wifiNet != null && (host.startsWith("192.168.") || host.startsWith("172."))) {
            try {
                return wifiNet.socketFactory.createSocket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(host, port), timeoutMs)
                }
            } catch (_: Exception) {}
        }

        return try {
            Socket(Proxy.NO_PROXY).apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, port), timeoutMs)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun handleDirectFallback(client: Socket, clientOut: OutputStream, headerBytes: ByteArray) {
        val headerStr = String(headerBytes, Charsets.ISO_8859_1)
        val firstLineEnd = headerStr.indexOf("\r\n")
        if (firstLineEnd <= 0) {
            client.close()
            return
        }
        val parts = headerStr.substring(0, firstLineEnd).split(" ")
        if (parts.size < 2) {
            client.close()
            return
        }

        val method = parts[0].uppercase()
        val target = parts[1]

        if (method == "CONNECT") {
            val host = target.substringBeforeLast(':')
            val port = target.substringAfterLast(':', "443").toIntOrNull() ?: 443
            val remote = Socket(Proxy.NO_PROXY)
            remote.tcpNoDelay = true
            remote.connect(InetSocketAddress(host, port), 8000)

            val sepIdx = findHeaderEndOffset(headerBytes)
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()
            if (sepIdx in 1 until headerBytes.size) {
                remote.getOutputStream().write(headerBytes, sepIdx, headerBytes.size - sepIdx)
                remote.getOutputStream().flush()
            }
            spliceBidirectional(client, remote)
        } else if (target.startsWith("http://")) {
            val withoutScheme = target.removePrefix("http://")
            val slash = withoutScheme.indexOf('/')
            val authority = if (slash == -1) withoutScheme else withoutScheme.substring(0, slash)
            val path = if (slash == -1) "/" else withoutScheme.substring(slash)
            val host = authority.substringBeforeLast(':')
            val port = if (authority.contains(':')) authority.substringAfterLast(':').toIntOrNull() ?: 80 else 80

            val remote = Socket(Proxy.NO_PROXY)
            remote.tcpNoDelay = true
            remote.connect(InetSocketAddress(host, port), 8000)
            val rewritten = "$method $path HTTP/1.1" + headerStr.substring(firstLineEnd)
            remote.getOutputStream().write(rewritten.toByteArray(Charsets.ISO_8859_1))
            remote.getOutputStream().flush()
            spliceBidirectional(client, remote)
        } else {
            client.close()
        }
    }

    private fun spliceBidirectional(sockA: Socket, sockB: Socket) {
        val latch = java.util.concurrent.CountDownLatch(1)
        workerPool.execute {
            try {
                pumpStreamHalfClose(sockA, sockB)
            } finally {
                latch.countDown()
            }
        }
        try {
            pumpStreamHalfClose(sockB, sockA)
            latch.await()
        } finally {
            try { sockA.close() } catch (_: Exception) {}
            try { sockB.close() } catch (_: Exception) {}
        }
    }

    private fun pumpStreamHalfClose(src: Socket, dst: Socket) {
        try {
            val input = src.getInputStream()
            val output = dst.getOutputStream()
            val buf = ByteArray(BUFFER_BYTES)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                localBytesCounter.addAndGet(n.toLong())
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            try {
                dst.shutdownOutput()
            } catch (_: Exception) {}
        }
    }

    private fun readHttpHeaderBlock(input: InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream(1024)
        var matched = 0
        val pattern = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (out.size() < 32768) {
            val b = input.read()
            if (b == -1) return if (out.size() > 0) out.toByteArray() else null
            out.write(b)
            val byteVal = b.toByte()
            if (byteVal == pattern[matched]) {
                matched++
                if (matched == 4) {
                    return out.toByteArray()
                }
            } else {
                matched = if (byteVal == pattern[0]) 1 else 0
            }
        }
        return out.toByteArray()
    }

    private fun findHeaderEndOffset(buf: ByteArray): Int {
        for (i in 0..(buf.size - 4)) {
            if (buf[i] == '\r'.code.toByte() &&
                buf[i + 1] == '\n'.code.toByte() &&
                buf[i + 2] == '\r'.code.toByte() &&
                buf[i + 3] == '\n'.code.toByte()
            ) {
                return i + 4
            }
        }
        return buf.size
    }

    private fun probeBridgeSocket(network: Network?, host: String, port: Int, timeoutMs: Int): BridgePingMetrics? {
        var sock: Socket? = null
        return try {
            val t0 = SystemClock.elapsedRealtime()
            sock = if (network != null) {
                network.socketFactory.createSocket()
            } else {
                Socket(Proxy.NO_PROXY)
            }
            sock.tcpNoDelay = true
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            val req = "GET /api/ping HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
            sock.getOutputStream().flush()
            val rawResp = sock.getInputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (rawResp.contains("200") && rawResp.contains("antigravity-local-bridge")) {
                val rtt = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                var tunnels = 0
                var totalB = 0L
                var speedB = 0L
                val jsonStart = rawResp.indexOf('{')
                if (jsonStart >= 0) {
                    try {
                        val json = org.json.JSONObject(rawResp.substring(jsonStart))
                        val tr = json.optJSONObject("traffic")
                        if (tr != null) {
                            tunnels = tr.optInt("activeTunnels", 0)
                            totalB = tr.optLong("totalBytes", 0L)
                            speedB = tr.optLong("speedBps", 0L)
                        }
                    } catch (_: Exception) {}
                }
                BridgePingMetrics(rtt, tunnels, totalB, speedB)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {}
        }
    }

    fun findPhysicalWifiNetwork(context: Context): Network? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            @Suppress("DEPRECATION")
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

    private fun isAnyNetworkOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun extractHostOnly(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val clean = trimmed.removePrefix("http://").removePrefix("https://").substringBefore('/')
        return clean.substringBefore(':').takeIf { it.isNotBlank() }
    }
}
