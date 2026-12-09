package com.example.antigravity

import android.content.Context
import android.net.Network
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.InputStream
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
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

data class DiscoveredEndpoint(
    val url: String,
    val label: String,
    val rttMs: Long,
    val isUsbLoopback: Boolean,
    val isOfficialBridge: Boolean,
    val blockedByVpnTun: Boolean = false
)

internal fun interface DiscoveryClock {
    fun elapsedMs(): Long
}

internal data class NicDescriptor(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val ipv4Hosts: List<String>
)

internal fun interface HttpPingTransport {
    fun ping(baseUrl: String, isUsb: Boolean, useWifiNet: Boolean, blockedByVpn: Boolean): DiscoveredEndpoint?
}

/**
 * High-speed local endpoint discovery & channel diagnostics:
 * 1. USB / ADB Reverse Tunnel (`http://127.0.0.1:8765`, <1ms)
 * 2. UDP Broadcast Beacon (`255.255.255.255:8766` + physical LAN subnet broadcast, <15ms discovery)
 * 3. Physical Wi-Fi `Network` socket binding across all RFC1918 & CGNAT ranges to bypass/detect VPN TUN hijacking
 * 4. Parallel candidate probing & `/24` fallback TCP subnet sweep with `Proxy.NO_PROXY`.
 */
object LocalDiscoveryManager {

    const val DEFAULT_BRIDGE_PORT = 8765
    private const val DISCOVERY_UDP_PORT = 8766
    private const val TCP_CONNECT_TIMEOUT_MS = 200
    private const val HTTP_PING_TIMEOUT_MS = 350

    private val EXCLUDED_INTERFACE_PREFIXES = listOf(
        "tun", "utun", "wg", "tailscale", "tap", "ppp", "rmnet", "ccmni", "v4-rmnet", "lo", "dummy", "sit", "ip6tnl", "veth", "docker", "br-"
    )

    private val BRIDGE_SERVICE_REGEX = Regex(""""service"\s*:\s*"antigravity-local-bridge"""")

    private val probePool = Executors.newFixedThreadPool(16) { r ->
        Thread(r, "AgyDiscoveryProbe").apply { isDaemon = true }
    }

    private val systemClock = DiscoveryClock { SystemClock.elapsedRealtime() }

    private fun parseIpv4Octets(host: String?): IntArray? {
        val h = host?.trim()?.lowercase() ?: return null
        val parts = h.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val token = parts[i]
            if (token.isEmpty() || token.length > 3) return null
            if (token.length > 1 && token[0] == '0') return null
            for (ch in token) {
                if (ch !in '0'..'9') return null
            }
            val v = token.toInt()
            if (v !in 0..255) return null
            octets[i] = v
        }
        return octets
    }

    /**
     * Strict RFC1918 (`10/8`, `172.16/12`, `192.168/16`) + CGNAT (`100.64/10`) non-loopback IPv4 check.
     * Excludes loopback (`127/8`), link-local (`169.254/16`), and public `172.0-15.*`/`172.32+.*`.
     */
    fun isPrivateOrCgnatIpv4(host: String?): Boolean {
        val o = parseIpv4Octets(host) ?: return false
        val a = o[0]
        val b = o[1]
        if (a == 192 && b == 168) return true
        if (a == 10) return true
        if (a == 172 && b in 16..31) return true
        if (a == 100 && b in 64..127) return true
        return false
    }

    internal fun isWifiLanIpv4(host: String?): Boolean {
        val o = parseIpv4Octets(host) ?: return false
        val a = o[0]
        val b = o[1]
        return (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    internal fun isRemoteOrCgnatIpv4(host: String?): Boolean {
        val o = parseIpv4Octets(host) ?: return false
        val a = o[0]
        val b = o[1]
        return a == 10 || (a == 100 && b in 64..127)
    }

    fun isPrivateOrLocalHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase() ?: return false
        if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h.endsWith(".local")) {
            return true
        }
        val o = parseIpv4Octets(h)
        if (o != null) {
            if (o[0] == 127) return true
            return isPrivateOrCgnatIpv4(h)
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
                host == "127.0.0.1" || host == "localhost" ->
                    "🔌 USB数据线直连 ($host:${parsed.port.takeIf { it > 0 } ?: 80})"
                isWifiLanIpv4(host) ->
                    "🖥️ 局域网Wi-Fi直连 ($host)"
                isRemoteOrCgnatIpv4(host) ->
                    "🛡️ 异地组网直连 ($host)"
                host.contains("antigravity.google.com") ->
                    "☁️ 谷歌美国云端中转"
                else -> "🌐 外部网络 ($host)"
            }
        } catch (_: Exception) {
            "🌐 自定义地址"
        }
    }

    internal fun isAllowedPhysicalLanInterfaceName(name: String?): Boolean {
        val n = name?.trim()?.lowercase() ?: return false
        if (n.isEmpty()) return false
        return EXCLUDED_INTERFACE_PREFIXES.none { n.startsWith(it) }
    }

    internal fun interfacePriority(name: String?): Int {
        val n = name?.trim()?.lowercase() ?: return 99
        if (!isAllowedPhysicalLanInterfaceName(n)) return 99
        return when {
            n.startsWith("wlan") -> 0
            n.startsWith("eth") -> 1
            else -> 2
        }
    }

    internal fun isPhysicalInterfaceCandidate(
        ifName: String?,
        hasNotVpnCap: Boolean,
        isWifiOrEthTransport: Boolean
    ): Boolean {
        if (!hasNotVpnCap || !isWifiOrEthTransport) return false
        if (ifName != null && !isAllowedPhysicalLanInterfaceName(ifName)) return false
        return true
    }

    internal fun extractPrivateSubnetPrefixes(nics: List<NicDescriptor>): List<String> {
        val prefixes = ArrayList<String>()
        val orderedNics = nics
            .filter { it.isUp && !it.isLoopback && isAllowedPhysicalLanInterfaceName(it.name) }
            .sortedBy { interfacePriority(it.name) }

        for (nic in orderedNics) {
            for (ip in nic.ipv4Hosts) {
                if (isPrivateOrCgnatIpv4(ip)) {
                    val prefix = ip.substringBeforeLast('.')
                    if (prefix.isNotEmpty() && !prefixes.contains(prefix)) {
                        prefixes.add(prefix)
                    }
                }
            }
        }

        prefixes.sortBy { prefix ->
            val sampleIp = "$prefix.1"
            val o = parseIpv4Octets(sampleIp)
            when {
                o != null && o[0] == 192 && o[1] == 168 -> 0
                o != null && o[0] == 172 && o[1] in 16..31 -> 1
                o != null && o[0] == 10 -> 2
                o != null && o[0] == 100 && o[1] in 64..127 -> 3
                else -> 4
            }
        }
        return prefixes
    }

    internal fun rankCandidateIps(
        hosts: Collection<String>,
        preferredHint: String? = null,
        activeLanPrefixes: List<String> = emptyList()
    ): List<String> {
        val normalizedHint = normalizeCandidateHost(preferredHint)
        val deduped = LinkedHashSet<String>()
        if (normalizedHint != null) {
            deduped.add(normalizedHint)
        }
        for (raw in hosts) {
            normalizeCandidateHost(raw)?.let { deduped.add(it) }
        }

        return deduped.sortedBy { host ->
            candidateRankScore(host, normalizedHint, activeLanPrefixes)
        }
    }

    private fun normalizeCandidateHost(raw: String?): String? {
        val clean = extractHostOnly(raw) ?: return null
        val lower = clean.lowercase()
        if (lower == "localhost" || lower == "127.0.0.1") return "127.0.0.1"
        val o = parseIpv4Octets(lower)
        if (o != null) {
            // Exclude unspecified, loopback other than 127.0.0.1, link-local 169.254.x.x, multicast >=224
            if (o[0] == 0 || o[0] >= 224) return null
            if (o[0] == 127) return "127.0.0.1"
            if (o[0] == 169 && o[1] == 254) return null
            return lower
        }
        return lower
    }

    private fun candidateRankScore(
        host: String,
        preferredHint: String?,
        activeLanPrefixes: List<String>
    ): Int {
        if (host == "127.0.0.1") return 0
        val prefix = host.substringBeforeLast('.', "")
        val sameSubnet = prefix.isNotEmpty() && activeLanPrefixes.contains(prefix)
        val is192 = host.startsWith("192.168.")
        val is172Priv = isWifiLanIpv4(host) && !is192
        val is10Or100 = isRemoteOrCgnatIpv4(host)
        val isHint = preferredHint != null && host == preferredHint

        return when {
            isHint && (is192 || sameSubnet) -> 1
            is192 && sameSubnet -> 2
            is192 -> 3
            isHint -> 4
            is172Priv && sameSubnet -> 5
            is10Or100 && sameSubnet -> 6
            is10Or100 -> 7
            is172Priv -> 8
            else -> 9
        }
    }

    internal fun parseUdpBeaconPayload(payload: String, senderIp: String?): List<String> {
        val (topPort, topIps) = extractTopLevelUdpBeaconFields(payload)
        val port = topPort?.takeIf { it in 1..65535 } ?: DEFAULT_BRIDGE_PORT

        val rawHosts = LinkedHashSet<String>()
        senderIp?.trim()?.takeIf { it.isNotBlank() }?.let { rawHosts.add(it) }
        rawHosts.addAll(topIps)

        val ranked = rankCandidateIps(rawHosts)
            .filter {
                it != "127.0.0.1" &&
                    !it.equals("localhost", ignoreCase = true) &&
                    it != "::1" &&
                    it != "[::1]"
            }
        return ranked.map { "http://$it:$port" }
    }

    private fun extractTopLevelUdpBeaconFields(payload: String): Pair<Int?, List<String>> {
        var port: Int? = null
        val ips = ArrayList<String>()
        val n = payload.length
        var i = 0
        while (i < n && payload[i].isWhitespace()) i++
        if (i >= n || payload[i] != '{') return null to emptyList()
        i++ // consume '{'

        fun skipWs() {
            while (i < n && payload[i].isWhitespace()) i++
        }

        fun readJsonString(): String? {
            if (i >= n || payload[i] != '"') return null
            i++ // consume opening '"'
            val sb = StringBuilder()
            while (i < n) {
                val c = payload[i++]
                when (c) {
                    '\\' -> if (i < n) sb.append(payload[i++])
                    '"' -> return sb.toString()
                    else -> sb.append(c)
                }
            }
            return null
        }

        fun skipJsonValue() {
            skipWs()
            if (i >= n) return
            when (payload[i]) {
                '"' -> readJsonString()
                '{', '[' -> {
                    var depth = 0
                    var inStr = false
                    var esc = false
                    while (i < n) {
                        val c = payload[i++]
                        if (inStr) {
                            if (esc) {
                                esc = false
                            } else if (c == '\\') {
                                esc = true
                            } else if (c == '"') {
                                inStr = false
                            }
                        } else {
                            when (c) {
                                '"' -> inStr = true
                                '{', '[' -> depth++
                                '}', ']' -> {
                                    depth--
                                    if (depth <= 0) return
                                }
                            }
                        }
                    }
                }
                else -> {
                    while (i < n) {
                        val c = payload[i]
                        if (c == ',' || c == '}' || c == ']' || c.isWhitespace()) break
                        i++
                    }
                }
            }
        }

        while (i < n) {
            skipWs()
            if (i >= n || payload[i] == '}') break
            if (payload[i] == ',') {
                i++
                continue
            }
            if (payload[i] != '"') {
                // Recover past unexpected token inside malformed JSON
                i++
                continue
            }
            val key = readJsonString() ?: break
            skipWs()
            if (i >= n || payload[i] != ':') continue
            i++ // consume ':'
            skipWs()
            when (key) {
                "port" -> {
                    val start = i
                    while (i < n && payload[i] in '0'..'9') i++
                    val nextChar = if (i < n) payload[i] else '}'
                    if (i > start && (nextChar == ',' || nextChar == '}' || nextChar.isWhitespace())) {
                        port = payload.substring(start, i).toIntOrNull()
                    } else {
                        i = start
                        skipJsonValue()
                    }
                }
                "ips" -> {
                    if (i < n && payload[i] == '[') {
                        i++ // consume '['
                        while (i < n) {
                            skipWs()
                            if (i >= n || payload[i] == ']') {
                                if (i < n) i++
                                break
                            }
                            if (payload[i] == '}') {
                                break
                            }
                            if (payload[i] == ',') {
                                i++
                                continue
                            }
                            if (payload[i] == '"') {
                                val item = readJsonString()?.trim()
                                if (!item.isNullOrBlank()) ips.add(item)
                            } else {
                                val before = i
                                skipJsonValue()
                                if (i == before) i++
                            }
                        }
                    } else {
                        skipJsonValue()
                    }
                }
                else -> skipJsonValue()
            }
        }
        return port to ips
    }

    internal fun parsePingHostname(body: String): String? {
        val match = Regex(""""hostname"\s*:\s*"([^"]*)"""").find(body)
        return match?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    internal fun extractHostOnly(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val noScheme = when {
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
            else -> trimmed
        }
        val clean = noScheme.substringBefore('/')
        if (clean.startsWith("[") && clean.contains("]")) {
            return clean.substringAfter("[").substringBefore("]").takeIf { it.isNotBlank() }
        }
        return clean.substringBefore(':').takeIf { it.isNotBlank() }
    }

    private fun findPhysicalWifiOrLanNetwork(context: Context): Network? {
        return LocalChannelMultiplexer.findPhysicalWifiNetwork(context)
    }

    /**
     * Quick check used by Auto Mode & Live HUD Capsule:
     * Checks USB `127.0.0.1:8765`, then ranks Saved Local URL + UDP LAN Broadcast (`8766`)
     * and probes them in parallel with short timeouts.
     */
    fun probePreferredLocalUrl(context: Context, savedLocalUrl: String?): DiscoveredEndpoint? {
        val wifiNet = findPhysicalWifiOrLanNetwork(context)
        val activePrefixes = getActivePrivateSubnetPrefixes()
        val transport = HttpPingTransport { baseUrl, isUsb, useWifiNet, blockedByVpn ->
            val net = if (useWifiNet) wifiNet else null
            probeSingleRoute(baseUrl, isUsb, network = net, blockedByVpn = blockedByVpn, clock = systemClock)
        }
        val engine = DiscoveryEngine(transport, probePool)
        val udpHits = discoverViaUdpBroadcast(context, timeoutMs = 180)
        return engine.probePreferredLocalUrl(
            savedLocalUrl = savedLocalUrl,
            udpCandidateUrls = udpHits,
            hasPhysicalWifi = wifiNet != null,
            activeLanPrefixes = activePrefixes
        )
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
            val withScheme = if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                raw
            } else {
                "http://$raw"
            }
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
                    probeHttpEndpoint(context, url, isUsb, wifiNet)?.let { results.add(it) }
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
                                probeHttpEndpoint(context, url, isUsb = false, wifiNet = wifiNet)?.let { results.add(it) }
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

        val snapshot = synchronized(results) { results.toList() }
        return snapshot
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
        val rawUrls = LinkedHashSet<String>()
        val wifiNet = findPhysicalWifiOrLanNetwork(context)
        val prefixes = getActivePrivateSubnetPrefixes()
        val targets = LinkedHashSet<String>().apply {
            add("255.255.255.255")
            for (prefix in prefixes) {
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
            while (true) {
                val remainingMs = (deadline - SystemClock.elapsedRealtime()).toInt()
                if (remainingMs <= 0) break
                sock.soTimeout = remainingMs
                val recv = DatagramPacket(buf, buf.size)
                sock.receive(recv)
                val senderIp = recv.address?.hostAddress
                val text = String(recv.data, 0, recv.length, Charsets.UTF_8)
                rawUrls.addAll(parseUdpBeaconPayload(text, senderIp))
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {}
        }

        // Re-rank all collected URLs globally against active physical LAN prefixes
        val portByHost = LinkedHashMap<String, Int>()
        for (url in rawUrls) {
            val host = extractHostOnly(url) ?: continue
            val port = try {
                URL(url).port.takeIf { it in 1..65535 } ?: DEFAULT_BRIDGE_PORT
            } catch (_: Exception) {
                DEFAULT_BRIDGE_PORT
            }
            portByHost.putIfAbsent(host, port)
        }
        val rankedHosts = rankCandidateIps(portByHost.keys, activeLanPrefixes = prefixes)
        return rankedHosts.map { host -> "http://$host:${portByHost[host] ?: DEFAULT_BRIDGE_PORT}" }
    }

    private fun isTcpPortOpen(ip: String, port: Int, timeoutMs: Int, wifiNet: Network?): Boolean {
        if (wifiNet != null && isPrivateOrCgnatIpv4(ip)) {
            try {
                wifiNet.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(ip, port), timeoutMs)
                    return true
                }
            } catch (_: Exception) {}
        }

        try {
            Socket(Proxy.NO_PROXY).use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                return true
            }
        } catch (_: Exception) {}

        return false
    }

    fun scanSubnetBridgeCandidates(
        context: Context,
        prefixes: List<String>,
        skipHosts: Set<String> = emptySet(),
        port: Int = DEFAULT_BRIDGE_PORT,
        timeoutMs: Int = 380
    ): List<String> {
        if (prefixes.isEmpty()) return emptyList()
        val wifiNet = findPhysicalWifiOrLanNetwork(context)
        val hits = Collections.synchronizedList(ArrayList<String>())
        val scanPool = Executors.newFixedThreadPool(48)
        try {
            val tasks = ArrayList<Callable<Unit>>()
            for (prefix in prefixes.take(2)) {
                for (hostOctet in 1..254) {
                    val ip = "$prefix.$hostOctet"
                    if (skipHosts.contains(ip)) continue
                    tasks.add(Callable {
                        if (isTcpPortOpen(ip, port, TCP_CONNECT_TIMEOUT_MS, wifiNet)) {
                            hits.add(ip)
                        }
                        Unit
                    })
                }
            }
            scanPool.invokeAll(tasks, timeoutMs.toLong().coerceAtLeast(150L), TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            scanPool.shutdownNow()
        }
        return synchronized(hits) { rankCandidateIps(hits, activeLanPrefixes = prefixes) }
    }

    private fun probeHttpEndpoint(
        context: Context,
        baseUrl: String,
        isUsb: Boolean,
        wifiNet: Network? = findPhysicalWifiOrLanNetwork(context)
    ): DiscoveredEndpoint? {
        if (isUsb || wifiNet == null) {
            return probeSingleRoute(baseUrl, isUsb, network = null, blockedByVpn = false, clock = systemClock)
        }

        val host = extractHostOnly(baseUrl)
        if (!isPrivateOrCgnatIpv4(host)) {
            return probeSingleRoute(baseUrl, isUsb = false, network = null, blockedByVpn = false, clock = systemClock)
        }

        // Probe default route and physical Wi-Fi route in parallel so VPN-hijack detection doesn't double latency
        val defaultFuture = probePool.submit(Callable {
            probeSingleRoute(baseUrl, isUsb = false, network = null, blockedByVpn = false, clock = systemClock)
        })
        val wifiFuture = probePool.submit(Callable {
            probeSingleRoute(baseUrl, isUsb = false, network = wifiNet, blockedByVpn = true, clock = systemClock)
        })

        val directHit = try {
            defaultFuture.get(HTTP_PING_TIMEOUT_MS + 120L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        }
        if (directHit != null) {
            wifiFuture.cancel(true)
            return directHit
        }
        return try {
            wifiFuture.get(HTTP_PING_TIMEOUT_MS + 120L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        }
    }

    internal fun probeSingleRoute(
        baseUrl: String,
        isUsb: Boolean,
        network: Network?,
        blockedByVpn: Boolean,
        clock: DiscoveryClock = systemClock
    ): DiscoveredEndpoint? {
        var conn: HttpURLConnection? = null
        try {
            val t0 = clock.elapsedMs()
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
            val rtt = (clock.elapsedMs() - t0).coerceAtLeast(1L)
            if (code == 200) {
                val body = readBoundedText(conn.inputStream, 65536)
                if (body.trimStart().startsWith("{") && BRIDGE_SERVICE_REGEX.containsMatchIn(body)) {
                    val hostname = parsePingHostname(body) ?: "PC"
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

    private fun readBoundedText(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream(1024)
        val buf = ByteArray(2048)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun getActivePrivateSubnetPrefixes(): List<String> {
        val descriptors = ArrayList<NicDescriptor>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (nif in interfaces) {
                val hosts = ArrayList<String>()
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { hosts.add(it) }
                    }
                }
                descriptors.add(
                    NicDescriptor(
                        name = nif.name.orEmpty(),
                        isUp = nif.isUp,
                        isLoopback = nif.isLoopback,
                        ipv4Hosts = hosts
                    )
                )
            }
        } catch (_: Exception) {}
        return extractPrivateSubnetPrefixes(descriptors)
    }
}

internal class DiscoveryEngine(
    private val transport: HttpPingTransport,
    private val executor: java.util.concurrent.ExecutorService
) {
    fun probePreferredLocalUrl(
        savedLocalUrl: String?,
        udpCandidateUrls: List<String>,
        hasPhysicalWifi: Boolean,
        activeLanPrefixes: List<String> = emptyList()
    ): DiscoveredEndpoint? {
        // 1. USB ADB reverse tunnel (<2ms)
        transport.ping("http://127.0.0.1:${LocalDiscoveryManager.DEFAULT_BRIDGE_PORT}", true, false, false)?.let {
            return it
        }

        // 2. Collect saved URL + UDP hits and rank physical LAN IPs first
        val urlByHost = LinkedHashMap<String, String>()
        val normalizedSaved = savedLocalUrl?.trim()?.removeSuffix("/")?.takeIf { it.isNotBlank() }?.let { raw ->
            val withScheme = if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                raw
            } else {
                "http://$raw"
            }
            try {
                val u = URL(withScheme)
                val hostPart = u.host
                val portPart = if (u.port in 1..65535) u.port else LocalDiscoveryManager.DEFAULT_BRIDGE_PORT
                if (!hostPart.isNullOrBlank()) "${u.protocol}://$hostPart:$portPart" else withScheme
            } catch (_: Exception) {
                withScheme
            }
        }
        if (!normalizedSaved.isNullOrBlank()) {
            val host = LocalDiscoveryManager.extractHostOnly(normalizedSaved)
            if (host != null && host != "127.0.0.1" && host != "localhost") {
                urlByHost[host] = normalizedSaved
            } else if (host == "127.0.0.1" || host == "localhost") {
                if (!normalizedSaved.endsWith(":${LocalDiscoveryManager.DEFAULT_BRIDGE_PORT}")) {
                    transport.ping(normalizedSaved, true, false, false)?.let { return it }
                }
            }
        }
        for (url in udpCandidateUrls) {
            val cleanUrl = url.trim().removeSuffix("/")
            val host = LocalDiscoveryManager.extractHostOnly(cleanUrl) ?: continue
            if (host != "127.0.0.1" && host != "localhost") {
                urlByHost.putIfAbsent(host, cleanUrl)
            }
        }

        if (urlByHost.isEmpty()) return null
        val savedHost = LocalDiscoveryManager.extractHostOnly(normalizedSaved)
        val rankedHosts = LocalDiscoveryManager.rankCandidateIps(
            hosts = urlByHost.keys,
            preferredHint = savedHost,
            activeLanPrefixes = activeLanPrefixes
        ).take(8)

        data class DiscoveryAttempt(
            val rank: Int,
            val isDirect: Boolean,
            val endpoint: DiscoveredEndpoint?
        )

        val ecs = ExecutorCompletionService<DiscoveryAttempt>(executor)
        val allFutures = ArrayList<Future<DiscoveryAttempt>>(rankedHosts.size * 2)
        val totalTasksPerRank = IntArray(rankedHosts.size)
        val completedTasksPerRank = IntArray(rankedHosts.size)
        var pendingDirectCount = 0

        // Wave 1: Submit direct route probes for all ranked hosts first
        for (idx in rankedHosts.indices) {
            val host = rankedHosts[idx]
            val url = urlByHost[host]!!
            totalTasksPerRank[idx]++
            pendingDirectCount++
            allFutures.add(
                ecs.submit(Callable {
                    DiscoveryAttempt(idx, isDirect = true, endpoint = transport.ping(url, false, false, false))
                })
            )
        }
        // Wave 2: Submit physical Wi-Fi bypass probes for private/CGNAT candidates concurrently
        if (hasPhysicalWifi) {
            for (idx in rankedHosts.indices) {
                val host = rankedHosts[idx]
                if (LocalDiscoveryManager.isPrivateOrCgnatIpv4(host)) {
                    val url = urlByHost[host]!!
                    totalTasksPerRank[idx]++
                    allFutures.add(
                        ecs.submit(Callable {
                            DiscoveryAttempt(idx, isDirect = false, endpoint = transport.ping(url, false, true, true))
                        })
                    )
                }
            }
        }

        fun isBetter(candidate: DiscoveredEndpoint, current: DiscoveredEndpoint, candidateRank: Int, currentRank: Int): Boolean {
            if (candidate.blockedByVpnTun != current.blockedByVpnTun) {
                return !candidate.blockedByVpnTun
            }
            return candidateRank < currentRank
        }

        fun canAnythingBeat(bestRank: Int, bestEndpoint: DiscoveredEndpoint): Boolean {
            if (bestEndpoint.blockedByVpnTun && pendingDirectCount > 0) return true
            val limit = if (bestEndpoint.blockedByVpnTun) rankedHosts.size else bestRank
            for (r in 0 until limit) {
                if (completedTasksPerRank[r] < totalTasksPerRank[r]) return true
            }
            return false
        }

        var bestRank = Int.MAX_VALUE
        var bestEndpoint: DiscoveredEndpoint? = null
        val globalDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(650L)
        var graceDeadlineNs: Long? = null
        var remaining = allFutures.size

        try {
            while (remaining > 0) {
                val now = System.nanoTime()
                val effectiveDeadline = if (graceDeadlineNs != null) minOf(globalDeadlineNs, graceDeadlineNs) else globalDeadlineNs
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
                if (attempt.isDirect) pendingDirectCount--

                val ep = attempt.endpoint
                if (ep != null) {
                    val cur = bestEndpoint
                    if (cur == null || isBetter(ep, cur, attempt.rank, bestRank)) {
                        bestEndpoint = ep
                        bestRank = attempt.rank
                    }
                    if (graceDeadlineNs == null) {
                        graceDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(60L)
                    }
                }

                val curBest = bestEndpoint
                if (curBest != null && !canAnythingBeat(bestRank, curBest)) {
                    break
                }
            }
        } finally {
            allFutures.forEach { it.cancel(true) }
        }
        return bestEndpoint
    }
}
