package com.example.antigravity

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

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
    val speedBps: Long = 0L,
    val bridgePort: Int = LocalChannelMultiplexer.PC_BRIDGE_PORT,
    val wifiInterface: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val bridgeHost: String?
        get() = endpointHost.takeIf { it.isNotBlank() }
}

data class HttpResult(
    val ok: Boolean,
    val statusCode: Int,
    val body: String,
    val contentType: String = "application/json",
    val latencyMs: Long = 0L,
    val error: String? = null
)

internal fun interface MultiplexerClock {
    fun elapsedMs(): Long
    fun wallTimeMs(): Long = System.currentTimeMillis()
}

internal data class BridgePingMetrics(
    val rttMs: Long,
    val activeTunnels: Int,
    val totalBytes: Long,
    val speedBps: Long
)

internal sealed class BridgeProbeOutcome {
    data class Success(val metrics: BridgePingMetrics) : BridgeProbeOutcome()
    data class HardFailure(val reason: String) : BridgeProbeOutcome()
    object Timeout : BridgeProbeOutcome()
}

internal sealed class BridgeSocketAttempt {
    data class Connected(val socket: Socket) : BridgeSocketAttempt()
    data class Failed(val isHardFailure: Boolean, val reason: String) : BridgeSocketAttempt()
}

internal data class NetworkEnvironmentSnapshot(
    val hasPhysicalWifi: Boolean,
    val wifiInterfaceName: String?,
    val isOnline: Boolean,
    val activeLanPrefixes: List<String> = emptyList(),
    val localWifiIps: Set<String> = emptySet()
)

internal data class NetworkCandidate(
    val interfaceName: String?,
    val hasNotVpnCap: Boolean,
    val isWifi: Boolean,
    val isEthernet: Boolean,
    val hasNonLoopbackIpv4: Boolean
)

data class BridgeStreamResult(
    val statusCode: Int,
    val reasonPhrase: String,
    val contentType: String,
    val headers: Map<String, String>,
    val inputStream: InputStream
)

internal interface BridgeProbeTransport {
    fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome
    fun discoverUdpHosts(timeoutMs: Int): List<String>
    fun discoverSubnetHosts(activeLanPrefixes: List<String>, skipHosts: Set<String>, port: Int, timeoutMs: Int): List<String> = emptyList()
    fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt
    fun executeBridgeHttpGet(
        host: String,
        port: Int,
        path: String,
        bindWifiNet: Boolean,
        timeoutMs: Int
    ): HttpResult
}

internal interface ProxyOverrideRegistrar {
    fun setProxyOverride(port: Int, onComplete: () -> Unit)
    fun clearProxyOverride()
}

/**
 * Local loopback HTTP/HTTPS multiplexer (`127.0.0.1:<port>`) bound to WebView via
 * `ProxyController`. Keeps the WebView 100% on the original `https://antigravity.google.com`
 * web interface while seamlessly switching underlying transport between:
 * 1. USB Wired (`127.0.0.1:8765` via `adb reverse`)
 * 2. Wi-Fi LAN (`192.168.x.x:8765` / `172.16-31.x.x:8765` bound to physical `wlan0` bypassing VPN TUN)
 * 3. Group / VPN LAN (`10.x.x.x:8765` / `100.64-127.x.x:8765`, physical Wi-Fi first with default fallback)
 * 4. Cloud Direct (phone default network)
 * with zero page reloads and fail-fast failover.
 */
object LocalChannelMultiplexer {

    internal const val PC_BRIDGE_PORT = 8765
    private const val BUFFER_BYTES = 128 * 1024
    private const val PREFS_NAME = "antigravity_prefs"
    private const val KEY_LOCAL_BRIDGE_URL = "local_bridge_target_url"
    private const val DEFAULT_BRIDGE_URL = ""

    private val localBytesCounter = AtomicLong(0L)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedWifiNetwork: Network? = null

    @Volatile
    private var cachedWifiInterface: String? = null

    private val callbacksRegistered = AtomicBoolean(false)
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

    private val probeCoordExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AgyProbeCoord").apply { isDaemon = true }
    }
    private val probePool: ExecutorService = Executors.newFixedThreadPool(16) { r ->
        Thread(r, "AgyProbeWorker").apply { isDaemon = true }
    }
    private val workerPool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "AgyRelayWorker").apply { isDaemon = true }
    }

    private val systemClock = object : MultiplexerClock {
        override fun elapsedMs(): Long = SystemClock.elapsedRealtime()
        override fun wallTimeMs(): Long = System.currentTimeMillis()
    }

    private val _linkStateFlow = MutableStateFlow(LinkSnapshot(LinkKind.CLOUD, "", null))
    val linkStateFlow: StateFlow<LinkSnapshot> = _linkStateFlow.asStateFlow()

    @Volatile
    var localRelayPort: Int = 0
        private set

    @Volatile
    var currentSnapshot: LinkSnapshot = _linkStateFlow.value
        private set

    private val stateMachine = LinkStateMachine(
        clock = systemClock,
        probePool = probePool,
        probeCoordExecutor = probeCoordExecutor,
        bytesCounter = localBytesCounter,
        onSnapshotPublished = { snap ->
            currentSnapshot = snap
            _linkStateFlow.value = snap
        },
        transportProvider = { ctx -> createAndroidProbeTransport(ctx) },
        envProvider = { ctx -> captureNetworkEnvironment(ctx) },
        savedHintProvider = { ctx -> readSavedLanHint(ctx) }
    )

    private val relayServer = LoopbackRelayServer(
        workerPool = workerPool,
        bytesCounter = localBytesCounter,
        openBridgeSocket = { ctx, savedHint -> stateMachine.openAvailableBridgeSocket(ctx, savedHint) },
        onDirectFailure = { /* handled cleanly with 502 */ }
    )

    private val androidProxyRegistrar = object : ProxyOverrideRegistrar {
        override fun setProxyOverride(port: Int, onComplete: () -> Unit) {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    val proxyConfig = ProxyConfig.Builder()
                        .addProxyRule("http://127.0.0.1:$port")
                        .addDirect()
                        .build()
                    ProxyController.getInstance().setProxyOverride(
                        proxyConfig,
                        { r -> r.run() },
                        { onComplete() }
                    )
                    return
                }
            } catch (_: Throwable) {
            }
            onComplete()
        }

        override fun clearProxyOverride() {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    ProxyController.getInstance().clearProxyOverride({ r -> r.run() }, {})
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun ensureStarted(context: Context) {
        startAsync(context) {}
    }

    fun startAsync(context: Context, onReady: () -> Unit) {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        registerNetworkCallbacks(appCtx)
        relayServer.startAsync(
            context = appCtx,
            proxyRegistrar = androidProxyRegistrar,
            onPortBound = { port -> localRelayPort = port },
            onReady = onReady
        )
    }

    @Synchronized
    fun stop() {
        val ctx = appContext
        if (ctx != null) {
            unregisterNetworkCallbacks(ctx)
        }
        cachedWifiNetwork = null
        cachedWifiInterface = null
        relayServer.stop(androidProxyRegistrar)
        localRelayPort = 0
        stateMachine.resetToCloud(ctx)
    }

    fun refreshLinkStateSync(context: Context, savedLanHostHint: String?): LinkSnapshot {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        return stateMachine.refreshLinkStateSync(appCtx, savedLanHostHint)
    }

    fun onNetworkChanged(context: Context, savedLanHint: String?) {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        stateMachine.onNetworkChanged(appCtx, savedLanHint)
    }

    fun openBridgeHttpConnection(context: Context, path: String, timeoutMs: Int = 2500): HttpResult {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        return stateMachine.openBridgeHttpConnection(appCtx, path, timeoutMs)
    }

    fun openBridgeStreamingPost(
        context: Context,
        path: String,
        contentType: String,
        connectProtocolVersion: String?,
        body: ByteArray,
        timeoutMs: Int = 60000
    ): BridgeStreamResult? {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        val sock = stateMachine.openAvailableBridgeSocket(appCtx, readSavedLanHint(appCtx)) ?: return null
        return try {
            sock.soTimeout = timeoutMs
            val req = StringBuilder(256)
                .append("POST ").append(path).append(" HTTP/1.1\r\n")
                .append("Host: 127.0.0.1:").append(PC_BRIDGE_PORT).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Connect-Protocol-Version: ").append(connectProtocolVersion ?: "1").append("\r\n")
                .append("Content-Length: ").append(body.size).append("\r\n")
                .append("Connection: close\r\n\r\n")
                .toString()
                .toByteArray(Charsets.ISO_8859_1)
            val out = sock.getOutputStream()
            out.write(req)
            if (body.isNotEmpty()) {
                out.write(body)
            }
            out.flush()

            val rawIn = BufferedInputStream(sock.getInputStream(), 16384)
            val headerBytes = readHttpResponseHeaderBytes(rawIn) ?: run {
                try { sock.close() } catch (_: Exception) {}
                return null
            }
            // Clear read timeout once headers arrive so long-lived Connect streams stay open indefinitely
            try { sock.soTimeout = 0 } catch (_: Exception) {}
            val headerStr = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerStr.split("\r\n")
            val statusParts = lines.firstOrNull()?.split(" ", limit = 3) ?: run {
                try { sock.close() } catch (_: Exception) {}
                return null
            }
            val statusCode = statusParts.getOrNull(1)?.toIntOrNull() ?: 502
            val reasonPhrase = statusParts.getOrNull(2)?.ifBlank { "OK" } ?: "OK"
            val respHeaders = LinkedHashMap<String, String>()
            var respContentType = "application/octet-stream"
            var isChunked = false
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val k = line.substring(0, colon).trim()
                val v = line.substring(colon + 1).trim()
                respHeaders[k] = v
                if (k.equals("Content-Type", ignoreCase = true) && v.isNotBlank()) {
                    respContentType = v.substringBefore(';').trim()
                } else if (k.equals("Transfer-Encoding", ignoreCase = true) &&
                    v.contains("chunked", ignoreCase = true)
                ) {
                    isChunked = true
                }
            }
            val payloadStream: InputStream = if (isChunked) {
                ChunkedBridgeInputStream(rawIn, sock)
            } else {
                SocketClosingInputStream(rawIn, sock)
            }
            BridgeStreamResult(
                statusCode = statusCode,
                reasonPhrase = reasonPhrase,
                contentType = respContentType,
                headers = respHeaders,
                inputStream = payloadStream
            )
        } catch (_: Exception) {
            try { sock.close() } catch (_: Exception) {}
            null
        }
    }

    private fun readHttpResponseHeaderBytes(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var matched = 0
        val pat = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (out.size() < 16384) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            val bv = b.toByte()
            if (bv == pat[matched]) {
                matched++
                if (matched == 4) return out.toByteArray()
            } else {
                matched = if (bv == pat[0]) 1 else 0
            }
        }
        return null
    }

    private class SocketClosingInputStream(
        private val delegate: InputStream,
        private val sock: Socket
    ) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun close() {
            try { delegate.close() } catch (_: Exception) {}
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private class ChunkedBridgeInputStream(
        private val rawIn: InputStream,
        private val sock: Socket
    ) : InputStream() {
        private var currentChunkRemaining = 0
        private var eof = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n == 1) (one[0].toInt() and 0xFF) else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof) return -1
            if (len == 0) return 0
            while (currentChunkRemaining == 0) {
                val sizeLine = readCrLfLine() ?: run {
                    eof = true
                    return -1
                }
                val hex = sizeLine.substringBefore(';').trim()
                if (hex.isEmpty()) continue
                val parsed = hex.toIntOrNull(16) ?: run {
                    eof = true
                    return -1
                }
                if (parsed == 0) {
                    eof = true
                    return -1
                }
                currentChunkRemaining = parsed
            }
            val toRead = minOf(len, currentChunkRemaining)
            val n = rawIn.read(b, off, toRead)
            if (n <= 0) {
                eof = true
                return -1
            }
            currentChunkRemaining -= n
            if (currentChunkRemaining == 0) {
                // Consume trailing CRLF after chunk payload
                val c1 = rawIn.read()
                if (c1 == '\r'.code) {
                    rawIn.read()
                }
            }
            return n
        }

        private fun readCrLfLine(): String? {
            val sb = StringBuilder(16)
            while (sb.length < 256) {
                val b = rawIn.read()
                if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) {
                    if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                        sb.deleteCharAt(sb.length - 1)
                    }
                    return sb.toString()
                }
                sb.append(b.toChar())
            }
            return sb.toString()
        }

        override fun close() {
            try { rawIn.close() } catch (_: Exception) {}
            try { sock.close() } catch (_: Exception) {}
        }
    }

    fun findPhysicalWifiNetwork(context: Context): Network? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            @Suppress("DEPRECATION")
            val all = cm.allNetworks
            val candidates = ArrayList<Pair<Network, NetworkCandidate>>()
            for (net in all) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                val lp = cm.getLinkProperties(net)
                val ifName = lp?.interfaceName
                val hasIpv4 = lp?.linkAddresses?.any { la ->
                    val addr = la.address
                    addr is Inet4Address && !addr.isLoopbackAddress
                } ?: true // If linkAddresses unavailable on some OEM, don't reject solely on empty list
                val candidate = NetworkCandidate(
                    interfaceName = ifName,
                    hasNotVpnCap = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                    isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    isEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                    hasNonLoopbackIpv4 = if (lp != null && lp.linkAddresses.isNotEmpty()) hasIpv4 else true
                )
                candidates.add(net to candidate)
            }

            val bestIdx = selectBestNetworkCandidateIndex(candidates.map { it.second })
            if (bestIdx >= 0) {
                val (bestNet, bestCand) = candidates[bestIdx]
                cachedWifiNetwork = bestNet
                cachedWifiInterface = bestCand.interfaceName
                bestNet
            } else {
                // Fallback to cached callback network only if it still has valid capabilities
                val cached = cachedWifiNetwork
                if (cached != null) {
                    val caps = cm.getNetworkCapabilities(cached)
                    val lp = cm.getLinkProperties(cached)
                    if (caps != null &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                        (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                        (lp?.interfaceName == null || LocalDiscoveryManager.isAllowedPhysicalLanInterfaceName(lp.interfaceName))
                    ) {
                        cachedWifiInterface = lp?.interfaceName ?: cachedWifiInterface
                        return cached
                    }
                }
                cachedWifiNetwork = null
                cachedWifiInterface = null
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---- Pure-Kotlin testable policy helpers ----

    internal fun shouldBindPhysicalWifi(host: String?): Boolean {
        return LocalDiscoveryManager.isPrivateOrCgnatIpv4(host)
    }

    internal fun classifyBridgeLinkKind(host: String): LinkKind {
        val h = host.trim().lowercase()
        return when {
            h == "127.0.0.1" || h == "localhost" -> LinkKind.WIRED
            LocalDiscoveryManager.isWifiLanIpv4(h) -> LinkKind.WIRELESS
            else -> LinkKind.REMOTE_LAN
        }
    }

    internal fun evaluateFastPathMiss(
        isHardFailure: Boolean,
        wifiAvailable: Boolean,
        priorMisses: Int,
        maxTransientMisses: Int = 2
    ): Pair<Boolean, Int> {
        if (isHardFailure || !wifiAvailable) {
            return true to 0
        }
        val nextMisses = priorMisses + 1
        return if (nextMisses > maxTransientMisses) {
            true to 0
        } else {
            false to nextMisses
        }
    }

    internal fun selectBestNetworkCandidateIndex(candidates: List<NetworkCandidate>): Int {
        var bestIndex = -1
        var bestScore = Int.MAX_VALUE
        for (i in candidates.indices) {
            val c = candidates[i]
            if (!c.hasNotVpnCap) continue
            if (!c.isWifi && !c.isEthernet) continue
            if (!c.hasNonLoopbackIpv4) continue
            if (c.interfaceName != null && !LocalDiscoveryManager.isAllowedPhysicalLanInterfaceName(c.interfaceName)) {
                continue
            }
            val ifaceScore = if (c.interfaceName != null) {
                LocalDiscoveryManager.interfacePriority(c.interfaceName) * 10
            } else {
                15
            }
            val transportScore = if (c.isWifi) 0 else 1
            val totalScore = ifaceScore + transportScore
            if (totalScore < bestScore) {
                bestScore = totalScore
                bestIndex = i
            }
        }
        return bestIndex
    }

    private val HTTP_200_STATUS_REGEX = Regex("""^HTTP/\d\.\d\s+200\b""")
    private val BRIDGE_SERVICE_REGEX = Regex(""""service"\s*:\s*"antigravity-local-bridge"""")
    private val CHUNKED_TRANSFER_REGEX = Regex("""(?im)^Transfer-Encoding:\s*[^\r\n]*\bchunked\b""")

    internal fun parseBridgePingMetrics(rawHttpOrJson: String, rttMs: Long): BridgePingMetrics? {
        val looksLikeHttp = rawHttpOrJson.startsWith("HTTP/", ignoreCase = true) ||
            rawHttpOrJson.contains("\r\n\r\n")
        val body = if (looksLikeHttp) {
            val statusLine = rawHttpOrJson.substringBefore("\r\n")
            if (!HTTP_200_STATUS_REGEX.containsMatchIn(statusLine)) return null
            val headerBoundary = rawHttpOrJson.indexOf("\r\n\r\n")
            if (headerBoundary < 0) return null
            rawHttpOrJson.substring(headerBoundary + 4)
        } else {
            rawHttpOrJson
        }

        val trimmedBody = body.trimStart()
        if (!trimmedBody.startsWith("{")) return null
        if (!BRIDGE_SERVICE_REGEX.containsMatchIn(trimmedBody)) return null

        val tunnels = Regex(""""activeTunnels"\s*:\s*(\d+)""").find(trimmedBody)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val totalBytes = Regex(""""totalBytes"\s*:\s*(\d+)""").find(trimmedBody)
            ?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val speedBps = Regex(""""speedBps"\s*:\s*(\d+)""").find(trimmedBody)
            ?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

        return BridgePingMetrics(
            rttMs = rttMs.coerceAtLeast(1L),
            activeTunnels = tunnels,
            totalBytes = totalBytes,
            speedBps = speedBps
        )
    }

    internal fun readBoundedHttpResponse(input: InputStream, maxBodyBytes: Int = 65536): String {
        val headerBuf = ByteArrayOutputStream(512)
        var matched = 0
        val pattern = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        var headerEnd = false

        while (headerBuf.size() < 16384) {
            val b = input.read()
            if (b == -1) break
            headerBuf.write(b)
            val bv = b.toByte()
            if (bv == pattern[matched]) {
                matched++
                if (matched == 4) {
                    headerEnd = true
                    break
                }
            } else {
                matched = if (bv == pattern[0]) 1 else 0
            }
        }

        val headerStr = headerBuf.toString(Charsets.UTF_8.name())
        if (!headerEnd) return headerStr

        val isChunked = CHUNKED_TRANSFER_REGEX.containsMatchIn(headerStr)
        val contentLengthMatch = Regex("""(?im)^Content-Length:\s*(\d+)\s*$""").find(headerStr)
        val contentLength = contentLengthMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val bodyBuf = ByteArrayOutputStream(contentLength?.coerceIn(64, maxBodyBytes) ?: 1024)
        val chunk = ByteArray(2048)

        if (isChunked) {
            readChunkedBody(input, bodyBuf, maxBodyBytes, chunk)
        } else if (contentLength != null) {
            var remaining = contentLength.coerceAtMost(maxBodyBytes)
            while (remaining > 0) {
                val n = input.read(chunk, 0, minOf(chunk.size, remaining))
                if (n <= 0) break
                bodyBuf.write(chunk, 0, n)
                remaining -= n
            }
        } else {
            var total = 0
            while (total < maxBodyBytes) {
                val n = input.read(chunk, 0, minOf(chunk.size, maxBodyBytes - total))
                if (n <= 0) break
                bodyBuf.write(chunk, 0, n)
                total += n
            }
        }
        return headerStr + bodyBuf.toString(Charsets.UTF_8.name())
    }

    private fun readCrlfLine(input: InputStream, maxLen: Int = 4096): String? {
        val buf = ByteArrayOutputStream(64)
        var prevCr = false
        while (buf.size() < maxLen) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1.name())
            }
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val end = if (prevCr && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.ISO_8859_1)
            }
            prevCr = (b == '\r'.code)
            buf.write(b)
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private fun readChunkedBody(
        input: InputStream,
        bodyBuf: ByteArrayOutputStream,
        maxBodyBytes: Int,
        scratch: ByteArray
    ) {
        while (bodyBuf.size() < maxBodyBytes) {
            val sizeLine = readCrlfLine(input) ?: break
            val hexLen = sizeLine.substringBefore(';').trim()
            if (hexLen.isEmpty()) continue
            val chunkSize = hexLen.toIntOrNull(16) ?: break
            if (chunkSize < 0) break
            if (chunkSize == 0) {
                // Drain optional trailer lines until blank line
                while (true) {
                    val trailer = readCrlfLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }

            var remaining = chunkSize
            while (remaining > 0 && bodyBuf.size() < maxBodyBytes) {
                val allowed = minOf(scratch.size, remaining, maxBodyBytes - bodyBuf.size())
                val n = input.read(scratch, 0, allowed)
                if (n <= 0) return
                bodyBuf.write(scratch, 0, n)
                remaining -= n
            }
            // Skip any remaining bytes of this chunk if maxBodyBytes cap was hit
            while (remaining > 0) {
                val n = input.read(scratch, 0, minOf(scratch.size, remaining))
                if (n <= 0) return
                remaining -= n
            }
            // Consume trailing CRLF after chunk payload
            readCrlfLine(input) ?: break
        }
    }

    internal fun buildBadGatewayResponse(detail: String = "Bad Gateway"): ByteArray {
        val bodyBytes = detail.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 502 Bad Gateway\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val headerBytes = headers.toByteArray(Charsets.ISO_8859_1)
        return headerBytes + bodyBytes
    }

    internal fun extractHostOnly(raw: String?): String? {
        return LocalDiscoveryManager.extractHostOnly(raw)
    }

    // ---- Android Wiring Helpers ----

    private fun registerNetworkCallbacks(context: Context) {
        val cm = try {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (_: Throwable) {
            null
        } ?: return
        if (!callbacksRegistered.compareAndSet(false, true)) return
        var wifiCb: ConnectivityManager.NetworkCallback? = null
        var wifiRegistered = false
        try {
            val wifiReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

            val createdWifiCb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val lp = try { cm.getLinkProperties(network) } catch (_: Exception) { null }
                    if (lp?.interfaceName == null || LocalDiscoveryManager.isAllowedPhysicalLanInterfaceName(lp.interfaceName)) {
                        cachedWifiNetwork = network
                        cachedWifiInterface = lp?.interfaceName
                    }
                    onNetworkChanged(context, readSavedLanHint(context))
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    val ifName = linkProperties.interfaceName
                    if (ifName == null || LocalDiscoveryManager.isAllowedPhysicalLanInterfaceName(ifName)) {
                        cachedWifiNetwork = network
                        cachedWifiInterface = ifName
                    }
                    onNetworkChanged(context, readSavedLanHint(context))
                }

                override fun onLost(network: Network) {
                    if (cachedWifiNetwork == network) {
                        cachedWifiNetwork = null
                        cachedWifiInterface = null
                    }
                    stateMachine.onPhysicalWifiLost(context)
                    onNetworkChanged(context, readSavedLanHint(context))
                }
            }
            wifiCb = createdWifiCb

            val defaultCb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkChanged(context, readSavedLanHint(context))
                }

                override fun onLost(network: Network) {
                    onNetworkChanged(context, readSavedLanHint(context))
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    onNetworkChanged(context, readSavedLanHint(context))
                }
            }

            wifiNetworkCallback = createdWifiCb
            defaultNetworkCallback = defaultCb
            cm.registerNetworkCallback(wifiReq, createdWifiCb)
            wifiRegistered = true
            cm.registerDefaultNetworkCallback(defaultCb)
        } catch (_: Throwable) {
            if (wifiRegistered && wifiCb != null) {
                try { cm.unregisterNetworkCallback(wifiCb) } catch (_: Throwable) {}
            }
            wifiNetworkCallback = null
            defaultNetworkCallback = null
            callbacksRegistered.set(false)
        }
    }

    private fun unregisterNetworkCallbacks(context: Context) {
        if (!callbacksRegistered.compareAndSet(true, false)) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            wifiNetworkCallback?.let {
                try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {}
            }
            defaultNetworkCallback?.let {
                try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {}
            }
        } catch (_: Throwable) {
        } finally {
            wifiNetworkCallback = null
            defaultNetworkCallback = null
        }
    }

    private fun readSavedLanHint(context: Context?): String? {
        val ctx = context ?: appContext ?: return DEFAULT_BRIDGE_URL
        return try {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getString(KEY_LOCAL_BRIDGE_URL, DEFAULT_BRIDGE_URL)
        } catch (_: Exception) {
            DEFAULT_BRIDGE_URL
        }
    }

    private fun captureNetworkEnvironment(context: Context?): NetworkEnvironmentSnapshot {
        val ctx = context ?: appContext
        val wifiNet = if (ctx != null) findPhysicalWifiNetwork(ctx) else null
        val wifiIps = try {
            val cm = ctx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val lp = if (wifiNet != null && cm != null) cm.getLinkProperties(wifiNet) else null
            lp?.linkAddresses
                ?.mapNotNull { la -> (la.address as? Inet4Address)?.takeIf { !it.isLoopbackAddress }?.hostAddress }
                ?.filter { LocalDiscoveryManager.isPrivateOrCgnatIpv4(it) }
                ?.distinct()
                ?.toSet()
                ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
        val activePrefixes = wifiIps
            .map { it.substringBeforeLast('.') }
            .distinct()
        return NetworkEnvironmentSnapshot(
            hasPhysicalWifi = wifiNet != null,
            wifiInterfaceName = cachedWifiInterface,
            isOnline = if (ctx != null) isAnyNetworkOnline(ctx) else true,
            activeLanPrefixes = activePrefixes,
            localWifiIps = wifiIps
        )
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

    private fun isHardSocketError(t: Throwable): Boolean {
        return t is ConnectException ||
            t is NoRouteToHostException ||
            (t is SocketException && t.message?.contains("unreachable", ignoreCase = true) == true)
    }

    private fun createAndroidProbeTransport(context: Context?): BridgeProbeTransport {
        val ctx = context ?: appContext
        return object : BridgeProbeTransport {
            override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                val wifiNet = if (ctx != null && bindWifiNet && host != "127.0.0.1" && host != "localhost") {
                    findPhysicalWifiNetwork(ctx)
                } else {
                    null
                }
                if (bindWifiNet && host != "127.0.0.1" && host != "localhost" && wifiNet == null) {
                    return BridgeProbeOutcome.HardFailure("no_physical_wifi")
                }

                var sock: Socket? = null
                return try {
                    val t0 = systemClock.elapsedMs()
                    sock = if (wifiNet != null) {
                        wifiNet.socketFactory.createSocket()
                    } else {
                        Socket(Proxy.NO_PROXY)
                    }
                    sock.tcpNoDelay = true
                    sock.soTimeout = timeoutMs
                    sock.connect(InetSocketAddress(host, port), timeoutMs)
                    val req = "GET /api/ping HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
                    sock.getOutputStream().flush()
                    val rawResp = readBoundedHttpResponse(sock.getInputStream())
                    val rtt = (systemClock.elapsedMs() - t0).coerceAtLeast(1L)
                    val metrics = parseBridgePingMetrics(rawResp, rtt)
                    if (metrics != null) {
                        BridgeProbeOutcome.Success(metrics)
                    } else {
                        BridgeProbeOutcome.HardFailure("invalid_ping_response")
                    }
                } catch (e: SocketTimeoutException) {
                    BridgeProbeOutcome.Timeout
                } catch (e: Exception) {
                    if (isHardSocketError(e)) {
                        BridgeProbeOutcome.HardFailure(e.message ?: e.javaClass.simpleName)
                    } else {
                        BridgeProbeOutcome.Timeout
                    }
                } finally {
                    try { sock?.close() } catch (_: Exception) {}
                }
            }

            override fun discoverUdpHosts(timeoutMs: Int): List<String> {
                return if (ctx != null) LocalDiscoveryManager.discoverViaUdpQuick(ctx, timeoutMs) else emptyList()
            }

            override fun discoverSubnetHosts(
                activeLanPrefixes: List<String>,
                skipHosts: Set<String>,
                port: Int,
                timeoutMs: Int
            ): List<String> {
                return if (ctx != null) {
                    LocalDiscoveryManager.scanSubnetBridgeCandidates(ctx, activeLanPrefixes, skipHosts, port, timeoutMs)
                } else {
                    emptyList()
                }
            }

            override fun openBridgeSocket(
                host: String,
                port: Int,
                bindWifiNet: Boolean,
                timeoutMs: Int
            ): BridgeSocketAttempt {
                if (host == "127.0.0.1" || host == "localhost") {
                    return try {
                        val sock = Socket(Proxy.NO_PROXY).apply {
                            tcpNoDelay = true
                            connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                        }
                        BridgeSocketAttempt.Connected(sock)
                    } catch (e: Exception) {
                        BridgeSocketAttempt.Failed(isHardSocketError(e), e.message ?: "connect_failed")
                    }
                }

                val wifiNet = if (ctx != null && bindWifiNet) findPhysicalWifiNetwork(ctx) else null
                if (wifiNet != null) {
                    try {
                        val sock = wifiNet.socketFactory.createSocket().apply {
                            tcpNoDelay = true
                            connect(InetSocketAddress(host, port), timeoutMs)
                        }
                        return BridgeSocketAttempt.Connected(sock)
                    } catch (e: Exception) {
                        // For 192.168.* / 172.16-31.* when physical Wi-Fi exists, don't fall back into VPN TUN
                        if (LocalDiscoveryManager.isWifiLanIpv4(host)) {
                            return BridgeSocketAttempt.Failed(isHardSocketError(e), e.message ?: "wifi_connect_failed")
                        }
                    }
                }

                return try {
                    val sock = Socket(Proxy.NO_PROXY).apply {
                        tcpNoDelay = true
                        connect(InetSocketAddress(host, port), timeoutMs)
                    }
                    BridgeSocketAttempt.Connected(sock)
                } catch (e: Exception) {
                    BridgeSocketAttempt.Failed(isHardSocketError(e), e.message ?: "default_connect_failed")
                }
            }

            override fun executeBridgeHttpGet(
                host: String,
                port: Int,
                path: String,
                bindWifiNet: Boolean,
                timeoutMs: Int
            ): HttpResult {
                val normPath = if (path.startsWith("/")) path else "/$path"
                val url = URL("http://$host:$port$normPath")
                val wifiNet = if (ctx != null && bindWifiNet && host != "127.0.0.1" && host != "localhost") {
                    findPhysicalWifiNetwork(ctx)
                } else {
                    null
                }
                val t0 = systemClock.elapsedMs()
                var lastErr: Exception? = null

                val routesToTry = ArrayList<Network?>(2)
                if (wifiNet != null) {
                    routesToTry.add(wifiNet)
                    if (LocalDiscoveryManager.isRemoteOrCgnatIpv4(host)) {
                        routesToTry.add(null)
                    }
                } else {
                    routesToTry.add(null)
                }

                for (net in routesToTry) {
                    var conn: HttpURLConnection? = null
                    try {
                        conn = ((net?.openConnection(url, Proxy.NO_PROXY)
                            ?: url.openConnection(Proxy.NO_PROXY)) as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = timeoutMs
                            readTimeout = timeoutMs
                            instanceFollowRedirects = false
                            useCaches = false
                        }
                        val code = conn.responseCode
                        val contentType = conn.contentType ?: "application/json"
                        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        val latency = (systemClock.elapsedMs() - t0).coerceAtLeast(1L)
                        return HttpResult(
                            ok = code in 200..299,
                            statusCode = code,
                            body = body,
                            contentType = contentType,
                            latencyMs = latency
                        )
                    } catch (e: Exception) {
                        lastErr = e
                    } finally {
                        try { conn?.disconnect() } catch (_: Exception) {}
                    }
                }

                val latency = (systemClock.elapsedMs() - t0).coerceAtLeast(1L)
                return HttpResult(
                    ok = false,
                    statusCode = 503,
                    body = """{"ok":false,"fallback":"cloud"}""",
                    latencyMs = latency,
                    error = lastErr?.message ?: "bridge_unreachable"
                )
            }
        }
    }
}

// ---- Testable Pure-Kotlin Link State Machine (F6, F7, F8, F10) ----

internal class LinkStateMachine(
    private val clock: MultiplexerClock,
    private val probePool: ExecutorService,
    private val probeCoordExecutor: ExecutorService,
    private val bytesCounter: AtomicLong,
    private val onSnapshotPublished: (LinkSnapshot) -> Unit,
    private val transportProvider: (Context?) -> BridgeProbeTransport,
    private val envProvider: (Context?) -> NetworkEnvironmentSnapshot,
    private val savedHintProvider: (Context?) -> String?,
    private val bridgePort: Int = LocalChannelMultiplexer.PC_BRIDGE_PORT
) {
    private val refreshLock = Any()
    private val stateCommitLock = Any()
    private val pendingAsyncRefresh = AtomicBoolean(false)
    private val wifiEpoch = AtomicLong(0L)

    @Volatile
    private var lastContext: Context? = null

    @Volatile
    private var lastMeasureTimeMs = -1L

    @Volatile
    private var lastMeasureBytes = 0L

    @Volatile
    private var measuredAppSpeedBps = 0L

    @Volatile
    private var lastSubnetSweepEpoch = -1L

    @Volatile
    private var lastSubnetSweepElapsedMs = -60_000L

    private data class ActiveLinkEndpoint(
        val kind: LinkKind,
        val host: String?
    )

    @Volatile
    private var activeEndpoint = ActiveLinkEndpoint(LinkKind.CLOUD, null)

    val activePcHost: String?
        get() = activeEndpoint.host

    val activeLinkKind: LinkKind
        get() = activeEndpoint.kind

    @Volatile
    private var consecutiveLocalMisses: Int = 0

    private val liveTrafficFailures = AtomicInteger(0)

    @Volatile
    var currentSnapshot: LinkSnapshot = LinkSnapshot(
        kind = LinkKind.CLOUD,
        endpointHost = "",
        rttMs = null,
        bridgePort = bridgePort,
        timestampMs = 0L
    )
        private set

    private fun publish(snap: LinkSnapshot): LinkSnapshot {
        currentSnapshot = snap
        onSnapshotPublished(snap)
        return snap
    }

    private fun commitFallbackState(env: NetworkEnvironmentSnapshot, curBytes: Long = bytesCounter.get()): LinkSnapshot {
        synchronized(stateCommitLock) {
            consecutiveLocalMisses = 0
            liveTrafficFailures.set(0)
            val fallbackKind = if (env.isOnline) LinkKind.CLOUD else LinkKind.OFFLINE
            activeEndpoint = ActiveLinkEndpoint(fallbackKind, null)
            return publish(
                LinkSnapshot(
                    kind = fallbackKind,
                    endpointHost = "",
                    rttMs = null,
                    activeTunnels = 0,
                    totalBytesForwarded = curBytes,
                    speedBps = measuredAppSpeedBps,
                    bridgePort = bridgePort,
                    wifiInterface = env.wifiInterfaceName,
                    timestampMs = clock.wallTimeMs()
                )
            )
        }
    }

    fun resetToCloud(context: Context?) {
        lastContext = context ?: lastContext
        synchronized(refreshLock) {
            val env = envProvider(context ?: lastContext)
            commitFallbackState(env)
        }
    }

    @JvmOverloads
    fun onPhysicalWifiLost(context: Context? = null) {
        wifiEpoch.incrementAndGet()
        val ctx = context ?: lastContext
        val isOnline = try {
            envProvider(ctx).isOnline
        } catch (_: Exception) {
            true
        }
        synchronized(stateCommitLock) {
            if (activeEndpoint.kind == LinkKind.WIRELESS) {
                consecutiveLocalMisses = 0
                liveTrafficFailures.set(0)
                val fallbackKind = if (isOnline) LinkKind.CLOUD else LinkKind.OFFLINE
                activeEndpoint = ActiveLinkEndpoint(fallbackKind, null)
                publish(
                    LinkSnapshot(
                        kind = fallbackKind,
                        endpointHost = "",
                        rttMs = null,
                        activeTunnels = 0,
                        totalBytesForwarded = bytesCounter.get(),
                        speedBps = measuredAppSpeedBps,
                        bridgePort = bridgePort,
                        wifiInterface = null,
                        timestampMs = clock.wallTimeMs()
                    )
                )
            }
        }
    }

    @JvmOverloads
    fun invalidateActiveHost(context: Context?, expectedHost: String? = null) {
        val ctx = context ?: lastContext
        val env = try {
            envProvider(ctx)
        } catch (_: Exception) {
            NetworkEnvironmentSnapshot(false, null, true)
        }
        synchronized(stateCommitLock) {
            val cur = activeEndpoint.host
            if (cur != null && (expectedHost == null || cur == expectedHost)) {
                consecutiveLocalMisses = 0
                liveTrafficFailures.set(0)
                val fallbackKind = if (env.isOnline) LinkKind.CLOUD else LinkKind.OFFLINE
                activeEndpoint = ActiveLinkEndpoint(fallbackKind, null)
                publish(
                    LinkSnapshot(
                        kind = fallbackKind,
                        endpointHost = "",
                        rttMs = null,
                        activeTunnels = 0,
                        totalBytesForwarded = bytesCounter.get(),
                        speedBps = measuredAppSpeedBps,
                        bridgePort = bridgePort,
                        wifiInterface = env.wifiInterfaceName,
                        timestampMs = clock.wallTimeMs()
                    )
                )
            }
        }
    }

    fun onNetworkChanged(context: Context?, savedLanHint: String?) {
        val ctx = context ?: lastContext
        lastContext = ctx
        val env = try {
            envProvider(ctx)
        } catch (_: Exception) {
            NetworkEnvironmentSnapshot(false, null, true)
        }
        if (activeEndpoint.kind == LinkKind.WIRELESS && !env.hasPhysicalWifi) {
            onPhysicalWifiLost(ctx)
        }
        if (pendingAsyncRefresh.compareAndSet(false, true)) {
            val submitted = try {
                probeCoordExecutor.execute {
                    pendingAsyncRefresh.set(false)
                    refreshLinkStateSync(ctx, savedLanHint)
                }
                true
            } catch (_: Exception) {
                false
            }
            if (!submitted) {
                pendingAsyncRefresh.set(false)
            }
        }
    }

    fun refreshLinkStateSync(context: Context?, savedLanHostHint: String?): LinkSnapshot {
        val ctx = context ?: lastContext
        lastContext = ctx
        synchronized(refreshLock) {
            val startEpoch = wifiEpoch.get()
            val nowMs = clock.elapsedMs()
            val curBytes = bytesCounter.get()
            if (lastMeasureTimeMs < 0L) {
                lastMeasureTimeMs = nowMs
                lastMeasureBytes = curBytes
            } else {
                val dtMs = (nowMs - lastMeasureTimeMs).coerceAtLeast(1L)
                if (dtMs >= 900L) {
                    measuredAppSpeedBps = ((curBytes - lastMeasureBytes).coerceAtLeast(0L) * 1000L) / dtMs
                    lastMeasureTimeMs = nowMs
                    lastMeasureBytes = curBytes
                }
            }

            val transport = transportProvider(ctx)
            val env = envProvider(ctx)

            // 1. Wired USB (`127.0.0.1:8765`)
            val usbOutcome = transport.probePing("127.0.0.1", bridgePort, bindWifiNet = false, timeoutMs = 250)
            if (usbOutcome is BridgeProbeOutcome.Success) {
                val m = usbOutcome.metrics
                synchronized(stateCommitLock) {
                    consecutiveLocalMisses = 0
                    liveTrafficFailures.set(0)
                    activeEndpoint = ActiveLinkEndpoint(LinkKind.WIRED, "127.0.0.1")
                    return publish(
                        LinkSnapshot(
                            kind = LinkKind.WIRED,
                            endpointHost = "127.0.0.1",
                            rttMs = m.rttMs,
                            activeTunnels = m.activeTunnels,
                            totalBytesForwarded = maxOf(m.totalBytes, curBytes),
                            speedBps = maxOf(m.speedBps, measuredAppSpeedBps),
                            bridgePort = bridgePort,
                            wifiInterface = null,
                            timestampMs = clock.wallTimeMs()
                        )
                    )
                }
            }

            // 2. Fast-path on already-locked LAN / Remote host
            val currentHost = activeEndpoint.host
            if (!currentHost.isNullOrBlank() && currentHost != "127.0.0.1") {
                val currentKind = LocalChannelMultiplexer.classifyBridgeLinkKind(currentHost)
                if (currentKind == LinkKind.REMOTE_LAN && env.hasPhysicalWifi) {
                    val wirelessRaw = LinkedHashSet<String>()
                    LocalDiscoveryManager.extractHostOnly(savedLanHostHint)
                        ?.takeIf { LocalChannelMultiplexer.classifyBridgeLinkKind(it) == LinkKind.WIRELESS }
                        ?.let { wirelessRaw.add(it) }
                    for (url in transport.discoverUdpHosts(timeoutMs = 120)) {
                        LocalDiscoveryManager.extractHostOnly(url)
                            ?.takeIf { LocalChannelMultiplexer.classifyBridgeLinkKind(it) == LinkKind.WIRELESS }
                            ?.let { wirelessRaw.add(it) }
                    }
                    if (wirelessRaw.isNotEmpty()) {
                        val rankedWireless = LocalDiscoveryManager.rankCandidateIps(
                            hosts = wirelessRaw,
                            preferredHint = LocalDiscoveryManager.extractHostOnly(savedLanHostHint),
                            activeLanPrefixes = env.activeLanPrefixes
                        ).take(4)
                        val wirelessWinner = probeCandidatesParallel(
                            transport = transport,
                            rankedHosts = rankedWireless,
                            hasPhysicalWifi = true
                        )
                        if (wirelessWinner != null) {
                            val wHost = wirelessWinner.host
                            val wMetrics = wirelessWinner.metrics
                            val latestWifiEnv = envProvider(ctx)
                            synchronized(stateCommitLock) {
                                if (wifiEpoch.get() != startEpoch || !latestWifiEnv.hasPhysicalWifi) {
                                    return commitFallbackState(latestWifiEnv, curBytes)
                                }
                                consecutiveLocalMisses = 0
                                liveTrafficFailures.set(0)
                                activeEndpoint = ActiveLinkEndpoint(LinkKind.WIRELESS, wHost)
                                return publish(
                                    LinkSnapshot(
                                        kind = LinkKind.WIRELESS,
                                        endpointHost = wHost,
                                        rttMs = wMetrics.rttMs,
                                        activeTunnels = wMetrics.activeTunnels,
                                        totalBytesForwarded = maxOf(wMetrics.totalBytes, curBytes),
                                        speedBps = maxOf(wMetrics.speedBps, measuredAppSpeedBps),
                                        bridgePort = bridgePort,
                                        wifiInterface = if (wirelessWinner.usedWifiNet && latestWifiEnv.hasPhysicalWifi) {
                                            latestWifiEnv.wifiInterfaceName
                                        } else {
                                            null
                                        },
                                        timestampMs = clock.wallTimeMs()
                                    )
                                )
                            }
                        }
                    }
                }

                val bindWifi = LocalChannelMultiplexer.shouldBindPhysicalWifi(currentHost) && env.hasPhysicalWifi
                val outcome = probeSingleCandidate(transport, currentHost, bridgePort, bindWifi, timeoutMs = 450)
                if (outcome is BridgeProbeOutcome.Success) {
                    val kind = currentKind
                    val m = outcome.metrics
                    val latestEnv = if (kind == LinkKind.WIRELESS) envProvider(ctx) else env
                    synchronized(stateCommitLock) {
                        if (kind == LinkKind.WIRELESS && (wifiEpoch.get() != startEpoch || !latestEnv.hasPhysicalWifi)) {
                            return commitFallbackState(latestEnv, curBytes)
                        }
                        consecutiveLocalMisses = 0
                        liveTrafficFailures.set(0)
                        activeEndpoint = ActiveLinkEndpoint(kind, currentHost)
                        return publish(
                            LinkSnapshot(
                                kind = kind,
                                endpointHost = currentHost,
                                rttMs = m.rttMs,
                                activeTunnels = m.activeTunnels,
                                totalBytesForwarded = maxOf(m.totalBytes, curBytes),
                                speedBps = maxOf(m.speedBps, measuredAppSpeedBps),
                                bridgePort = bridgePort,
                                wifiInterface = if (kind == LinkKind.WIRELESS && bindWifi && latestEnv.hasPhysicalWifi) {
                                    latestEnv.wifiInterfaceName
                                } else {
                                    null
                                },
                                timestampMs = clock.wallTimeMs()
                            )
                        )
                    }
                }

                val kindForMiss = currentKind
                val currentEnv = envProvider(ctx)
                if (kindForMiss == LinkKind.WIRELESS && (wifiEpoch.get() != startEpoch || !currentEnv.hasPhysicalWifi)) {
                    return commitFallbackState(currentEnv, curBytes)
                }

                val isHard = outcome is BridgeProbeOutcome.HardFailure
                val (shouldDrop, nextMisses) = LocalChannelMultiplexer.evaluateFastPathMiss(
                    isHardFailure = isHard,
                    wifiAvailable = currentEnv.hasPhysicalWifi || kindForMiss == LinkKind.REMOTE_LAN,
                    priorMisses = consecutiveLocalMisses
                )
                consecutiveLocalMisses = nextMisses
                if (!shouldDrop) {
                    synchronized(stateCommitLock) {
                        val curEp = activeEndpoint
                        if (curEp.kind == LinkKind.WIRELESS && (wifiEpoch.get() != startEpoch || !currentEnv.hasPhysicalWifi || curEp.host.isNullOrBlank())) {
                            return commitFallbackState(currentEnv, curBytes)
                        }
                        return publish(currentSnapshot.copy(timestampMs = clock.wallTimeMs()))
                    }
                }
                synchronized(stateCommitLock) {
                    activeEndpoint = ActiveLinkEndpoint(activeEndpoint.kind, null)
                    liveTrafficFailures.set(0)
                }
            }

            // 3. Parallel Ranked Discovery (completion-ordered with bounded global deadline)
            val rawHosts = LinkedHashSet<String>()
            val hintHost = LocalDiscoveryManager.extractHostOnly(savedLanHostHint)
                ?.takeIf { it != "127.0.0.1" && it != "localhost" && !env.localWifiIps.contains(it) }
            if (hintHost != null) rawHosts.add(hintHost)
            for (url in transport.discoverUdpHosts(timeoutMs = 180)) {
                LocalDiscoveryManager.extractHostOnly(url)
                    ?.takeIf { it != "127.0.0.1" && it != "localhost" && !env.localWifiIps.contains(it) }
                    ?.let { rawHosts.add(it) }
            }

            val rankedHosts = LocalDiscoveryManager.rankCandidateIps(
                hosts = rawHosts,
                preferredHint = hintHost,
                activeLanPrefixes = env.activeLanPrefixes
            ).filter { it != "127.0.0.1" }.take(8)

            var winner = if (rankedHosts.isNotEmpty()) {
                probeCandidatesParallel(
                    transport = transport,
                    rankedHosts = rankedHosts,
                    hasPhysicalWifi = env.hasPhysicalWifi
                )
            } else {
                null
            }

            // 3b. Subnet /24 TCP sweep fallback when router drops UDP broadcast or PC DHCP IP changed
            if (winner == null && env.hasPhysicalWifi && env.activeLanPrefixes.isNotEmpty()) {
                val curEpoch = wifiEpoch.get()
                val curNowMs = clock.elapsedMs()
                val epochChanged = curEpoch != lastSubnetSweepEpoch
                if (epochChanged || (curNowMs - lastSubnetSweepElapsedMs >= 12_000L)) {
                    lastSubnetSweepEpoch = curEpoch
                    lastSubnetSweepElapsedMs = curNowMs
                    val subnetHits = transport.discoverSubnetHosts(
                        activeLanPrefixes = env.activeLanPrefixes,
                        skipHosts = env.localWifiIps,
                        port = bridgePort,
                        timeoutMs = 380
                    ).filter { !rawHosts.contains(it) && it != "127.0.0.1" && !env.localWifiIps.contains(it) }
                    if (subnetHits.isNotEmpty()) {
                        winner = probeCandidatesParallel(
                            transport = transport,
                            rankedHosts = subnetHits.take(6),
                            hasPhysicalWifi = env.hasPhysicalWifi
                        )
                    }
                }
            }

            if (winner != null) {
                val host = winner.host
                val kind = LocalChannelMultiplexer.classifyBridgeLinkKind(host)
                val m = winner.metrics
                val latestEnv = if (kind == LinkKind.WIRELESS) envProvider(ctx) else env
                synchronized(stateCommitLock) {
                    if (kind == LinkKind.WIRELESS && (wifiEpoch.get() != startEpoch || !latestEnv.hasPhysicalWifi)) {
                        return commitFallbackState(latestEnv, curBytes)
                    }
                    consecutiveLocalMisses = 0
                    liveTrafficFailures.set(0)
                    activeEndpoint = ActiveLinkEndpoint(kind, host)
                    return publish(
                        LinkSnapshot(
                            kind = kind,
                            endpointHost = host,
                            rttMs = m.rttMs,
                            activeTunnels = m.activeTunnels,
                            totalBytesForwarded = maxOf(m.totalBytes, curBytes),
                            speedBps = maxOf(m.speedBps, measuredAppSpeedBps),
                            bridgePort = bridgePort,
                            wifiInterface = if (winner.usedWifiNet && latestEnv.hasPhysicalWifi) {
                                latestEnv.wifiInterfaceName
                            } else {
                                null
                            },
                            timestampMs = clock.wallTimeMs()
                        )
                    )
                }
            }

            // 4. Fallback to Cloud / Offline
            return commitFallbackState(envProvider(ctx), curBytes)
        }
    }

    private data class CandidateProbeAttempt(
        val rank: Int,
        val host: String,
        val usedWifiNet: Boolean,
        val outcome: BridgeProbeOutcome
    )

    private data class WinningCandidate(
        val rank: Int,
        val host: String,
        val usedWifiNet: Boolean,
        val metrics: BridgePingMetrics
    )

    private fun probeCandidatesParallel(
        transport: BridgeProbeTransport,
        rankedHosts: List<String>,
        hasPhysicalWifi: Boolean
    ): WinningCandidate? {
        val ecs = ExecutorCompletionService<CandidateProbeAttempt>(probePool)
        val allFutures = ArrayList<Future<CandidateProbeAttempt>>(rankedHosts.size * 2)
        val totalTasksPerRank = IntArray(rankedHosts.size)
        val completedTasksPerRank = IntArray(rankedHosts.size)
        val wifiDonePerRank = BooleanArray(rankedHosts.size)

        // Wave 1: 1 primary probe per ranked candidate
        for (idx in rankedHosts.indices) {
            val host = rankedHosts[idx]
            val bindWifi = LocalChannelMultiplexer.shouldBindPhysicalWifi(host) && hasPhysicalWifi
            totalTasksPerRank[idx]++
            if (!bindWifi) wifiDonePerRank[idx] = true
            allFutures.add(
                ecs.submit(Callable {
                    val outcome = transport.probePing(host, bridgePort, bindWifiNet = bindWifi, timeoutMs = 350)
                    CandidateProbeAttempt(idx, host, bindWifi, outcome)
                })
            )
        }
        // Wave 2: Concurrent default-route probe for REMOTE_LAN (10.* / 100.64-127.*) when physical Wi-Fi exists
        if (hasPhysicalWifi) {
            for (idx in rankedHosts.indices) {
                val host = rankedHosts[idx]
                if (LocalDiscoveryManager.isRemoteOrCgnatIpv4(host)) {
                    totalTasksPerRank[idx]++
                    allFutures.add(
                        ecs.submit(Callable {
                            val outcome = transport.probePing(host, bridgePort, bindWifiNet = false, timeoutMs = 350)
                            CandidateProbeAttempt(idx, host, usedWifiNet = false, outcome = outcome)
                        })
                    )
                }
            }
        }

        fun isBetter(cand: WinningCandidate, cur: WinningCandidate): Boolean {
            if (cand.rank != cur.rank) return cand.rank < cur.rank
            return cand.usedWifiNet && !cur.usedWifiNet
        }

        fun canAnythingBeat(cur: WinningCandidate): Boolean {
            for (r in 0 until cur.rank) {
                if (completedTasksPerRank[r] < totalTasksPerRank[r]) return true
            }
            if (!cur.usedWifiNet && !wifiDonePerRank[cur.rank]) return true
            return false
        }

        var best: WinningCandidate? = null
        val globalDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(650L)
        var graceDeadlineNs: Long? = null
        var remaining = allFutures.size

        try {
            while (remaining > 0) {
                val now = System.nanoTime()
                val g = graceDeadlineNs
                val effectiveDeadline = if (g != null) minOf(globalDeadlineNs, g) else globalDeadlineNs
                val waitNs = effectiveDeadline - now
                if (waitNs <= 0L) break

                val completed = ecs.poll(waitNs, TimeUnit.NANOSECONDS) ?: break
                remaining--
                val attempt = try {
                    completed.get()
                } catch (_: Exception) {
                    null
                } ?: continue

                completedTasksPerRank[attempt.rank]++
                if (attempt.usedWifiNet) wifiDonePerRank[attempt.rank] = true

                val out = attempt.outcome
                if (out is BridgeProbeOutcome.Success) {
                    val cand = WinningCandidate(attempt.rank, attempt.host, attempt.usedWifiNet, out.metrics)
                    val cur = best
                    if (cur == null || isBetter(cand, cur)) {
                        best = cand
                    }
                    if (graceDeadlineNs == null) {
                        graceDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(60L)
                    }
                }

                val curBest = best
                if (curBest != null && !canAnythingBeat(curBest)) {
                    break
                }
            }
        } finally {
            allFutures.forEach { it.cancel(true) }
        }
        return best
    }

    private fun probeSingleCandidate(
        transport: BridgeProbeTransport,
        host: String,
        port: Int,
        bindWifi: Boolean,
        timeoutMs: Int
    ): BridgeProbeOutcome {
        if (bindWifi && LocalDiscoveryManager.isRemoteOrCgnatIpv4(host)) {
            val ecs = ExecutorCompletionService<Pair<Boolean, BridgeProbeOutcome>>(probePool)
            val fWifi = ecs.submit(Callable { true to transport.probePing(host, port, bindWifiNet = true, timeoutMs = timeoutMs) })
            val fDefault = ecs.submit(Callable { false to transport.probePing(host, port, bindWifiNet = false, timeoutMs = timeoutMs) })
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong() + 100L)
            var sawTimeout = false
            var firstHardFailure: BridgeProbeOutcome.HardFailure? = null
            var completedCount = 0
            var remaining = 2
            try {
                while (remaining > 0) {
                    val waitNs = deadlineNs - System.nanoTime()
                    if (waitNs <= 0L) {
                        sawTimeout = true
                        break
                    }
                    val done = ecs.poll(waitNs, TimeUnit.NANOSECONDS)
                    if (done == null) {
                        sawTimeout = true
                        break
                    }
                    remaining--
                    completedCount++
                    val (_, outcome) = try { done.get() } catch (_: Exception) { false to BridgeProbeOutcome.Timeout }
                    if (outcome is BridgeProbeOutcome.Success) {
                        return outcome
                    }
                    if (outcome is BridgeProbeOutcome.HardFailure) {
                        if (firstHardFailure == null) firstHardFailure = outcome
                    } else {
                        sawTimeout = true
                    }
                }
            } finally {
                fWifi.cancel(true)
                fDefault.cancel(true)
            }
            return if (!sawTimeout && completedCount == 2 && firstHardFailure != null) {
                firstHardFailure
            } else {
                BridgeProbeOutcome.Timeout
            }
        }
        return transport.probePing(host, port, bindWifiNet = bindWifi, timeoutMs = timeoutMs)
    }

    fun openAvailableBridgeSocket(context: Context?, savedLanHintOverride: String? = null): Socket? {
        val ctx = context ?: lastContext
        val startEpoch = wifiEpoch.get()
        val endpoint = activeEndpoint
        val kind = endpoint.kind
        val host = endpoint.host
        val transport = transportProvider(ctx)

        // CRITICAL FIX (F8): Never probe savedHost when in CLOUD or OFFLINE mode!
        if (kind == LinkKind.CLOUD || kind == LinkKind.OFFLINE) {
            return null
        }

        // 1. Try active PC host
        if (!host.isNullOrBlank()) {
            val bindWifi = LocalChannelMultiplexer.shouldBindPhysicalWifi(host)
            when (val attempt = transport.openBridgeSocket(host, bridgePort, bindWifi, timeoutMs = 450)) {
                is BridgeSocketAttempt.Connected -> {
                    liveTrafficFailures.set(0)
                    return attempt.socket
                }
                is BridgeSocketAttempt.Failed -> {
                    // Only attempt savedHost handover when transitioning out of WIRED (USB unplugged)
                    if (kind == LinkKind.WIRED) {
                        val savedHost = LocalDiscoveryManager.extractHostOnly(
                            savedLanHintOverride ?: savedHintProvider(ctx)
                        )
                        if (!savedHost.isNullOrBlank() && savedHost != host && savedHost != "127.0.0.1") {
                            val savedBind = LocalChannelMultiplexer.shouldBindPhysicalWifi(savedHost)
                            val handover = transport.openBridgeSocket(savedHost, bridgePort, savedBind, timeoutMs = 450)
                            if (handover is BridgeSocketAttempt.Connected) {
                                val nextKind = LocalChannelMultiplexer.classifyBridgeLinkKind(savedHost)
                                val env = envProvider(ctx)
                                var committed = false
                                if (nextKind != LinkKind.WIRELESS || env.hasPhysicalWifi) {
                                    synchronized(stateCommitLock) {
                                        if (nextKind != LinkKind.WIRELESS || (wifiEpoch.get() == startEpoch && env.hasPhysicalWifi)) {
                                            activeEndpoint = ActiveLinkEndpoint(nextKind, savedHost)
                                            consecutiveLocalMisses = 0
                                            liveTrafficFailures.set(0)
                                            publish(
                                                LinkSnapshot(
                                                    kind = nextKind,
                                                    endpointHost = savedHost,
                                                    rttMs = 3L,
                                                    activeTunnels = currentSnapshot.activeTunnels,
                                                    totalBytesForwarded = bytesCounter.get(),
                                                    speedBps = measuredAppSpeedBps,
                                                    bridgePort = bridgePort,
                                                    wifiInterface = if (savedBind) env.wifiInterfaceName else null,
                                                    timestampMs = clock.wallTimeMs()
                                                )
                                            )
                                            committed = true
                                        }
                                    }
                                }
                                if (committed) {
                                    return handover.socket
                                }
                                try { handover.socket.close() } catch (_: Exception) {}
                            }
                        }
                    }

                    // Fast invalidation on hard failure or 2 consecutive live traffic failures
                    if (attempt.isHardFailure || liveTrafficFailures.incrementAndGet() >= 2) {
                        invalidateActiveHost(ctx, expectedHost = host)
                        onNetworkChanged(ctx, savedLanHintOverride ?: savedHintProvider(ctx))
                    }
                }
            }
        }
        return null
    }

    fun openBridgeHttpConnection(context: Context?, path: String, timeoutMs: Int = 2500): HttpResult {
        val ctx = context ?: lastContext
        lastContext = ctx
        val endpoint = activeEndpoint
        val kind = endpoint.kind
        val host = endpoint.host
        if (kind == LinkKind.CLOUD || kind == LinkKind.OFFLINE || host.isNullOrBlank()) {
            return HttpResult(
                ok = false,
                statusCode = 503,
                body = """{"ok":false,"fallback":"cloud"}""",
                latencyMs = 0L,
                error = "bridge_unavailable"
            )
        }
        val effectiveHost = if (kind == LinkKind.WIRED) "127.0.0.1" else host
        val bindWifi = effectiveHost != "127.0.0.1" && LocalChannelMultiplexer.shouldBindPhysicalWifi(effectiveHost)
        val result = transportProvider(ctx).executeBridgeHttpGet(
            host = effectiveHost,
            port = bridgePort,
            path = path,
            bindWifiNet = bindWifi,
            timeoutMs = timeoutMs
        )
        if (!result.ok && result.statusCode == 503) {
            invalidateActiveHost(ctx, expectedHost = host)
            onNetworkChanged(ctx, savedHintProvider(ctx))
        }
        return result
    }
}

// ---- Testable Loopback Proxy Relay Server (F8, F10) ----

internal class LoopbackRelayServer(
    private val workerPool: ExecutorService,
    private val bytesCounter: AtomicLong,
    private val openBridgeSocket: (Context?, String?) -> Socket?,
    private val directSocketFactory: (String, Int, Int) -> Socket = { host, port, timeoutMs ->
        Socket(Proxy.NO_PROXY).apply {
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), timeoutMs)
        }
    },
    private val onDirectFailure: (Exception) -> Unit = {}
) {
    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    var localRelayPort: Int = 0
        private set

    fun startAsync(
        context: Context?,
        proxyRegistrar: ProxyOverrideRegistrar,
        onPortBound: (Int) -> Unit = {},
        timeoutFallbackMs: Long = 600L,
        onReady: () -> Unit
    ) {
        val boundPort = synchronized(this) {
            val existing = serverSocket
            if (existing != null && !existing.isClosed && localRelayPort > 0) {
                localRelayPort
            } else {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("127.0.0.1", 0), 128)
                serverSocket = ss
                localRelayPort = ss.localPort
                onPortBound(localRelayPort)

                val t = Thread({
                    while (!ss.isClosed) {
                        try {
                            val client = ss.accept()
                            client.tcpNoDelay = true
                            workerPool.execute {
                                handleClientSocket(context, client)
                            }
                        } catch (_: Exception) {
                            if (ss.isClosed) break
                        }
                    }
                }, "AgyLoopbackAccept").apply { isDaemon = true }
                acceptThread = t
                t.start()
                localRelayPort
            }
        }

        val fired = AtomicBoolean(false)
        val fireOnce = {
            if (fired.compareAndSet(false, true)) {
                onReady()
            }
        }

        // Timeout fallback guard so onReady fires once even if ProxyController stalls
        val timeoutThread = Thread({
            try {
                Thread.sleep(timeoutFallbackMs)
                fireOnce()
            } catch (_: InterruptedException) {
            }
        }, "AgyProxyReadyWatch").apply { isDaemon = true }
        timeoutThread.start()

        try {
            proxyRegistrar.setProxyOverride(boundPort) {
                timeoutThread.interrupt()
                fireOnce()
            }
        } catch (_: Throwable) {
            timeoutThread.interrupt()
            fireOnce()
        }
    }

    @Synchronized
    fun stop(proxyRegistrar: ProxyOverrideRegistrar? = null) {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        } finally {
            serverSocket = null
            localRelayPort = 0
            acceptThread?.interrupt()
            acceptThread = null
        }
        try {
            proxyRegistrar?.clearProxyOverride()
        } catch (_: Throwable) {
        }
    }

    private fun handleClientSocket(context: Context?, client: Socket) {
        try {
            client.soTimeout = 12_000
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val headerBytes = readHttpHeaderBlock(clientIn) ?: run {
                client.close()
                return
            }
            client.soTimeout = 0

            val headerPreview = String(headerBytes, Charsets.ISO_8859_1)
            if (headerPreview.startsWith("GET /__agy_ls_mux ")) {
                handleLsWebSocketMux(context, client, clientIn, clientOut, headerPreview)
                return
            }

            val upstreamBridge = openBridgeSocket(context, null)
            if (upstreamBridge != null) {
                try {
                    upstreamBridge.tcpNoDelay = true
                    upstreamBridge.getOutputStream().write(headerBytes)
                    upstreamBridge.getOutputStream().flush()
                } catch (e: Exception) {
                    try { upstreamBridge.close() } catch (_: Exception) {}
                    throw e
                }
                spliceBidirectional(client, upstreamBridge)
                return
            }

            handleDirectFallback(client, clientOut, headerBytes)
        } catch (_: Exception) {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun handleDirectFallback(client: Socket, clientOut: OutputStream, headerBytes: ByteArray) {
        val headerStr = String(headerBytes, Charsets.ISO_8859_1)
        val firstLineEnd = headerStr.indexOf("\r\n")
        if (firstLineEnd <= 0) {
            sendBadGatewayAndClose(client, clientOut)
            return
        }
        val parts = headerStr.substring(0, firstLineEnd).split(" ")
        if (parts.size < 2) {
            sendBadGatewayAndClose(client, clientOut)
            return
        }

        val method = parts[0].uppercase()
        val target = parts[1]

        if (method == "CONNECT") {
            val (host, port) = parseHostPort(target, defaultPort = 443)
            if (host.isBlank() || port !in 1..65535) {
                sendBadGatewayAndClose(client, clientOut)
                return
            }
            var remote: Socket? = null
            try {
                remote = directSocketFactory(host, port, 8000)
                val sepIdx = findHeaderEndOffset(headerBytes)
                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
                if (sepIdx in 1 until headerBytes.size) {
                    remote.getOutputStream().write(headerBytes, sepIdx, headerBytes.size - sepIdx)
                    remote.getOutputStream().flush()
                }
            } catch (e: Exception) {
                onDirectFailure(e)
                try { remote?.close() } catch (_: Exception) {}
                sendBadGatewayAndClose(client, clientOut)
                return
            }
            spliceBidirectional(client, remote)
        } else if (target.startsWith("http://", ignoreCase = true)) {
            val withoutScheme = target.substring(7)
            val slash = withoutScheme.indexOf('/')
            val authority = if (slash == -1) withoutScheme else withoutScheme.substring(0, slash)
            val path = if (slash == -1) "/" else withoutScheme.substring(slash)
            val (host, port) = parseHostPort(authority, defaultPort = 80)
            if (host.isBlank() || port !in 1..65535) {
                sendBadGatewayAndClose(client, clientOut)
                return
            }

            var remote: Socket? = null
            try {
                remote = directSocketFactory(host, port, 8000)
                val rewritten = "$method $path HTTP/1.1" + headerStr.substring(firstLineEnd)
                remote.getOutputStream().write(rewritten.toByteArray(Charsets.ISO_8859_1))
                remote.getOutputStream().flush()
            } catch (e: Exception) {
                onDirectFailure(e)
                try { remote?.close() } catch (_: Exception) {}
                sendBadGatewayAndClose(client, clientOut)
                return
            }
            spliceBidirectional(client, remote)
        } else {
            sendBadGatewayAndClose(client, clientOut)
        }
    }

    private fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = authority.trim()
        if (trimmed.isEmpty()) return "" to -1
        if (trimmed.startsWith("[")) {
            val endBracket = trimmed.indexOf(']')
            if (endBracket <= 1) return "" to -1
            val host = trimmed.substring(1, endBracket)
            val rest = trimmed.substring(endBracket + 1)
            return when {
                rest.isEmpty() -> host to defaultPort
                rest.startsWith(":") -> {
                    val portStr = rest.substring(1)
                    val parsed = parseStrictPort(portStr)
                    host to parsed
                }
                else -> "" to -1
            }
        }
        val colonIdx = trimmed.lastIndexOf(':')
        return if (colonIdx == 0) {
            "" to -1
        } else if (colonIdx > 0) {
            if (trimmed.indexOf(':') != colonIdx) {
                // Unbracketed multi-colon authority (invalid IPv6/host:port)
                "" to -1
            } else {
                val host = trimmed.substring(0, colonIdx)
                val portStr = trimmed.substring(colonIdx + 1)
                host to parseStrictPort(portStr)
            }
        } else {
            trimmed to defaultPort
        }
    }

    private fun parseStrictPort(portStr: String): Int {
        if (portStr.isEmpty() || portStr.length > 5) return -1
        for (ch in portStr) {
            if (ch !in '0'..'9') return -1
        }
        val parsed = portStr.toIntOrNull() ?: return -1
        return if (parsed in 1..65535) parsed else -1
    }

    private fun sendBadGatewayAndClose(client: Socket, clientOut: OutputStream) {
        try {
            clientOut.write(LocalChannelMultiplexer.buildBadGatewayResponse())
            clientOut.flush()
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun spliceBidirectional(sockA: Socket, sockB: Socket) {
        val latch = CountDownLatch(1)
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
            val buf = ByteArray(128 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                bytesCounter.addAndGet(n.toLong())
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
        val out = ByteArrayOutputStream(1024)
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

    private fun handleLsWebSocketMux(
        context: Context?,
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        headerStr: String
    ) {
        var wsKey: String? = null
        for (line in headerStr.split("\r\n")) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals("Sec-WebSocket-Key", ignoreCase = true)) {
                wsKey = line.substring(idx + 1).trim()
                break
            }
        }
        if (wsKey.isNullOrBlank()) {
            sendBadGatewayAndClose(client, clientOut)
            return
        }

        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.ISO_8859_1))
        val accept = Base64.getEncoder().encodeToString(sha1)
        val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        clientOut.write(handshake.toByteArray(Charsets.ISO_8859_1))
        clientOut.flush()

        val wsWriteLock = Any()
        val activeStreams = ConcurrentHashMap<Int, BridgeStreamResult>()
        val closed = AtomicBoolean(false)

        fun sendWsFrame(opcode: Int, payload: ByteArray) {
            if (closed.get()) return
            synchronized(wsWriteLock) {
                if (closed.get()) return
                try {
                    clientOut.write(0x80 or (opcode and 0x0f))
                    val len = payload.size
                    when {
                        len < 126 -> clientOut.write(len)
                        len <= 65535 -> {
                            clientOut.write(126)
                            clientOut.write((len ushr 8) and 0xff)
                            clientOut.write(len and 0xff)
                        }
                        else -> {
                            clientOut.write(127)
                            val longLen = len.toLong()
                            for (shift in 56 downTo 0 step 8) {
                                clientOut.write(((longLen ushr shift) and 0xffL).toInt())
                            }
                        }
                    }
                    if (len > 0) clientOut.write(payload)
                    clientOut.flush()
                } catch (_: Exception) {
                    closed.set(true)
                }
            }
        }

        fun sendJson(obj: JSONObject) {
            sendWsFrame(0x1, obj.toString().toByteArray(Charsets.UTF_8))
        }

        val msgBuf = ByteArrayOutputStream(4096)
        try {
            while (!closed.get() && !client.isClosed) {
                val b0 = clientIn.read()
                if (b0 == -1) break
                val b1 = clientIn.read()
                if (b1 == -1) break
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0f
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) {
                    val h0 = clientIn.read(); val h1 = clientIn.read()
                    if (h0 == -1 || h1 == -1) break
                    len = ((h0 shl 8) or h1).toLong()
                } else if (len == 127L) {
                    var l = 0L
                    for (i in 0 until 8) {
                        val b = clientIn.read()
                        if (b == -1) { l = -1L; break }
                        l = (l shl 8) or (b.toLong() and 0xffL)
                    }
                    if (l < 0L) break
                    len = l
                }
                if (len > 16L * 1024L * 1024L) break
                val mask = ByteArray(4)
                if (masked) {
                    var read = 0
                    while (read < 4) {
                        val n = clientIn.read(mask, read, 4 - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read < 4) break
                }
                val payloadLen = len.toInt()
                val payload = ByteArray(payloadLen)
                var read = 0
                while (read < payloadLen) {
                    val n = clientIn.read(payload, read, payloadLen - read)
                    if (n <= 0) break
                    read += n
                }
                if (read < payloadLen) break
                if (masked) {
                    for (i in 0 until payloadLen) {
                        payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }

                when (opcode) {
                    0x8 -> break
                    0x9 -> sendWsFrame(0xA, payload)
                    0xA -> {}
                    0x0, 0x1 -> {
                        if (payloadLen > 0) msgBuf.write(payload)
                        if (fin) {
                            val text = msgBuf.toString("UTF-8")
                            msgBuf.reset()
                            val obj = try { JSONObject(text) } catch (_: Exception) { null } ?: continue
                            val type = obj.optString("t", "")
                            val id = obj.optInt("id", -1)
                            if (id < 0) continue
                            if (type == "abort") {
                                activeStreams.remove(id)?.let { s ->
                                    try { s.inputStream.close() } catch (_: Exception) {}
                                }
                            } else if (type == "req") {
                                val path = obj.optString("path", "").trimStart('/')
                                val ct = obj.optString("ct", "application/proto")
                                val b64 = obj.optString("b64", "")
                                workerPool.execute {
                                    var streamRes: BridgeStreamResult? = null
                                    try {
                                        if (context == null) {
                                            sendJson(JSONObject().apply {
                                                put("t", "err"); put("id", id); put("status", 503); put("msg", "no_context")
                                            })
                                            return@execute
                                        }
                                        val bodyBytes = if (b64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(b64)
                                        streamRes = LocalChannelMultiplexer.openBridgeStreamingPost(
                                            context = context,
                                            path = "/api/ls/$path",
                                            contentType = ct,
                                            connectProtocolVersion = "1",
                                            body = bodyBytes,
                                            timeoutMs = 60_000
                                        )
                                        if (streamRes == null) {
                                            sendJson(JSONObject().apply {
                                                put("t", "err"); put("id", id); put("status", 503); put("msg", "bridge_unavailable")
                                            })
                                            return@execute
                                        }
                                        activeStreams[id] = streamRes
                                        sendJson(JSONObject().apply {
                                            put("t", "hdr"); put("id", id); put("status", streamRes.statusCode); put("ct", streamRes.contentType)
                                        })
                                        val buf = ByteArray(32768)
                                        while (!closed.get()) {
                                            val n = streamRes.inputStream.read(buf)
                                            if (n <= 0) break
                                            bytesCounter.addAndGet(n.toLong())
                                            val chunkB64 = Base64.getEncoder().encodeToString(buf.copyOf(n))
                                            sendJson(JSONObject().apply {
                                                put("t", "data"); put("id", id); put("b64", chunkB64)
                                            })
                                        }
                                        sendJson(JSONObject().apply {
                                            put("t", "end"); put("id", id)
                                        })
                                    } catch (e: Exception) {
                                        if (!closed.get()) {
                                            sendJson(JSONObject().apply {
                                                put("t", "err"); put("id", id); put("status", 503); put("msg", e.message ?: "stream_err")
                                            })
                                        }
                                    } finally {
                                        activeStreams.remove(id)
                                        try { streamRes?.inputStream?.close() } catch (_: Exception) {}
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            closed.set(true)
            for (s in activeStreams.values) {
                try { s.inputStream.close() } catch (_: Exception) {}
            }
            activeStreams.clear()
            try { client.close() } catch (_: Exception) {}
        }
    }
}
