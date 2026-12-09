package com.example.antigravity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LocalChannelMultiplexerTest {

    @Test
    fun `LinkSnapshot preserves backward-compatible properties and new metadata`() {
        val snap = LinkSnapshot(
            kind = LinkKind.WIRELESS,
            endpointHost = "192.168.8.101",
            rttMs = 7L,
            activeTunnels = 2,
            totalBytesForwarded = 4096L,
            speedBps = 5120L,
            bridgePort = 8765,
            wifiInterface = "wlan0",
            timestampMs = 123456789L
        )
        assertEquals("192.168.8.101", snap.endpointHost)
        assertEquals("192.168.8.101", snap.bridgeHost)
        assertEquals(8765, snap.bridgePort)
        assertEquals(7L, snap.rttMs)
        assertEquals(2, snap.activeTunnels)
        assertEquals(4096L, snap.totalBytesForwarded)
        assertEquals(5120L, snap.speedBps)
        assertEquals("wlan0", snap.wifiInterface)
        assertEquals(123456789L, snap.timestampMs)

        val cloudSnap = LinkSnapshot(LinkKind.CLOUD, "", null)
        assertNull(cloudSnap.bridgeHost)
        assertEquals("", cloudSnap.endpointHost)
    }

    @Test
    fun `shouldBindPhysicalWifi and classifyBridgeLinkKind enforce strict RFC1918 and CGNAT rules`() {
        listOf("192.168.8.101", "10.0.0.5", "172.16.0.1", "172.31.255.1", "100.64.0.1", "100.127.0.1").forEach {
            assertTrue("shouldBindPhysicalWifi($it)", LocalChannelMultiplexer.shouldBindPhysicalWifi(it))
        }
        listOf("127.0.0.1", "localhost", "172.15.0.1", "172.32.0.1", "100.63.0.1", "100.128.0.1", "142.250.1.1").forEach {
            assertFalse("!shouldBindPhysicalWifi($it)", LocalChannelMultiplexer.shouldBindPhysicalWifi(it))
        }

        assertEquals(LinkKind.WIRED, LocalChannelMultiplexer.classifyBridgeLinkKind("127.0.0.1"))
        assertEquals(LinkKind.WIRELESS, LocalChannelMultiplexer.classifyBridgeLinkKind("192.168.8.101"))
        assertEquals(LinkKind.WIRELESS, LocalChannelMultiplexer.classifyBridgeLinkKind("172.16.1.2"))
        assertEquals(LinkKind.REMOTE_LAN, LocalChannelMultiplexer.classifyBridgeLinkKind("10.8.0.2"))
        assertEquals(LinkKind.REMOTE_LAN, LocalChannelMultiplexer.classifyBridgeLinkKind("100.64.1.5"))
    }

    @Test
    fun `evaluateFastPathMiss drops immediately on hard failure or lost wifi and tolerates 2 transient misses`() {
        assertEquals(true to 0, LocalChannelMultiplexer.evaluateFastPathMiss(isHardFailure = true, wifiAvailable = true, priorMisses = 0))
        assertEquals(true to 0, LocalChannelMultiplexer.evaluateFastPathMiss(isHardFailure = false, wifiAvailable = false, priorMisses = 0))
        assertEquals(false to 1, LocalChannelMultiplexer.evaluateFastPathMiss(isHardFailure = false, wifiAvailable = true, priorMisses = 0))
        assertEquals(false to 2, LocalChannelMultiplexer.evaluateFastPathMiss(isHardFailure = false, wifiAvailable = true, priorMisses = 1))
        assertEquals(true to 0, LocalChannelMultiplexer.evaluateFastPathMiss(isHardFailure = false, wifiAvailable = true, priorMisses = 2))
    }

    @Test
    fun `selectBestNetworkCandidateIndex prefers NOT_VPN wlan over eth and rejects tun or rmnet`() {
        val idx = LocalChannelMultiplexer.selectBestNetworkCandidateIndex(
            listOf(
                NetworkCandidate("tun0", hasNotVpnCap = false, isWifi = true, isEthernet = false, hasNonLoopbackIpv4 = true),
                NetworkCandidate("tun1", hasNotVpnCap = true, isWifi = true, isEthernet = false, hasNonLoopbackIpv4 = true),
                NetworkCandidate("rmnet_data0", hasNotVpnCap = true, isWifi = false, isEthernet = true, hasNonLoopbackIpv4 = true),
                NetworkCandidate("eth0", hasNotVpnCap = true, isWifi = false, isEthernet = true, hasNonLoopbackIpv4 = true),
                NetworkCandidate("wlan0", hasNotVpnCap = true, isWifi = true, isEthernet = false, hasNonLoopbackIpv4 = true)
            )
        )
        assertEquals(4, idx)
    }

    @Test
    fun `readBoundedHttpResponse stops at Content-Length without blocking on keep-alive`() {
        val body = """{"ok":true,"service":"antigravity-local-bridge","traffic":{"activeTunnels":3,"totalBytes":1024,"speedBps":5000}}"""
        val raw = "HTTP/1.1 200 OK\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: keep-alive\r\n\r\n$body"
        val parsedText = LocalChannelMultiplexer.readBoundedHttpResponse(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)))
        val metrics = LocalChannelMultiplexer.parseBridgePingMetrics(parsedText, rttMs = 4L)
        assertNotNull(metrics)
        assertEquals(4L, metrics!!.rttMs)
        assertEquals(3, metrics.activeTunnels)
        assertEquals(1024L, metrics.totalBytes)
        assertEquals(5000L, metrics.speedBps)
    }

    @Test
    fun `LinkStateMachine handles WIRED to WIRELESS to CLOUD failover and fast hard drop`() = runTest {
        val probePool = Executors.newFixedThreadPool(4)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            var now = 1000L
            val clock = object : MultiplexerClock {
                override fun elapsedMs(): Long = now
                override fun wallTimeMs(): Long = 1_700_000_000_000L + now
            }
            var usbAlive = true
            var wifiAlive = true
            var wifiTimeoutOnly = false
            var hasWifi = true
            var isOnline = true
            val published = MutableStateFlow(LinkSnapshot(LinkKind.CLOUD, "", null))

            val transport = object : BridgeProbeTransport {
                override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                    return when {
                        host == "127.0.0.1" && usbAlive ->
                            BridgeProbeOutcome.Success(BridgePingMetrics(1L, 1, 100L, 200L))
                        host == "192.168.8.101" && bindWifiNet && wifiAlive ->
                            BridgeProbeOutcome.Success(BridgePingMetrics(6L, 2, 500L, 1500L))
                        host == "192.168.8.101" && wifiTimeoutOnly ->
                            BridgeProbeOutcome.Timeout
                        else -> BridgeProbeOutcome.HardFailure("ECONNREFUSED")
                    }
                }

                override fun discoverUdpHosts(timeoutMs: Int): List<String> =
                    if (wifiAlive) listOf("http://192.168.8.101:8765") else emptyList()

                override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                    BridgeSocketAttempt.Failed(isHardFailure = true, reason = "unused")

                override fun executeBridgeHttpGet(
                    host: String,
                    port: Int,
                    path: String,
                    bindWifiNet: Boolean,
                    timeoutMs: Int
                ): HttpResult = HttpResult(true, 200, """{"ok":true}""")
            }

            val machine = LinkStateMachine(
                clock = clock,
                probePool = probePool,
                probeCoordExecutor = probeCoord,
                bytesCounter = AtomicLong(0L),
                onSnapshotPublished = { published.value = it },
                transportProvider = { transport },
                envProvider = { NetworkEnvironmentSnapshot(hasWifi, if (hasWifi) "wlan0" else null, isOnline, listOf("192.168.8")) },
                savedHintProvider = { "http://192.168.8.101:8765" }
            )

            // 1. WIRED
            val s1 = machine.refreshLinkStateSync(null, "http://192.168.8.101:8765")
            assertEquals(LinkKind.WIRED, s1.kind)
            assertEquals("127.0.0.1", s1.endpointHost)
            assertEquals(LinkKind.WIRED, published.value.kind)

            // 2. USB unplugged -> WIRELESS over wlan0
            usbAlive = false
            now += 1000L
            val s2 = machine.refreshLinkStateSync(null, "http://192.168.8.101:8765")
            assertEquals(LinkKind.WIRELESS, s2.kind)
            assertEquals("192.168.8.101", s2.endpointHost)
            assertEquals("wlan0", s2.wifiInterface)

            // 3. Transient Wi-Fi jitter (2 misses tolerated without flapping)
            wifiAlive = false
            wifiTimeoutOnly = true
            now += 1000L
            assertEquals(LinkKind.WIRELESS, machine.refreshLinkStateSync(null, "http://192.168.8.101:8765").kind)
            now += 1000L
            assertEquals(LinkKind.WIRELESS, machine.refreshLinkStateSync(null, "http://192.168.8.101:8765").kind)
            // 3rd consecutive timeout drops cleanly to CLOUD
            now += 1000L
            val s3 = machine.refreshLinkStateSync(null, "http://192.168.8.101:8765")
            assertEquals(LinkKind.CLOUD, s3.kind)
            assertEquals("", s3.endpointHost)

            // 4. Hard failure drops in 1 step (no 3-miss stall)
            wifiAlive = true
            wifiTimeoutOnly = false
            assertEquals(LinkKind.WIRELESS, machine.refreshLinkStateSync(null, "http://192.168.8.101:8765").kind)
            wifiAlive = false
            val s4 = machine.refreshLinkStateSync(null, "http://192.168.8.101:8765")
            assertEquals(LinkKind.CLOUD, s4.kind)

            // 5. Offline detection
            isOnline = false
            hasWifi = false
            assertEquals(LinkKind.OFFLINE, machine.refreshLinkStateSync(null, null).kind)
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `startAsync waits for ProxyOverrideRegistrar completion and stop cleans up`() {
        val workerPool = Executors.newCachedThreadPool()
        val relay = LoopbackRelayServer(workerPool, AtomicLong(0L), { _, _ -> null })
        try {
            val readyCount = AtomicInteger(0)
            val readyLatch = CountDownLatch(1)
            var deferredCallback: (() -> Unit)? = null

            val registrar = object : ProxyOverrideRegistrar {
                override fun setProxyOverride(port: Int, onComplete: () -> Unit) {
                    assertTrue(port > 0)
                    deferredCallback = onComplete
                }

                override fun clearProxyOverride() {}
            }

            relay.startAsync(
                context = null,
                proxyRegistrar = registrar,
                timeoutFallbackMs = 1500L,
                onReady = {
                    readyCount.incrementAndGet()
                    readyLatch.countDown()
                }
            )
            assertTrue(relay.localRelayPort > 0)
            assertEquals(0, readyCount.get())

            deferredCallback?.invoke()
            assertTrue(readyLatch.await(1, TimeUnit.SECONDS))
            assertEquals(1, readyCount.get())

            relay.stop(registrar)
            assertEquals(0, relay.localRelayPort)
        } finally {
            relay.stop(null)
            workerPool.shutdownNow()
        }
    }

    @Test
    fun `openBridgeHttpConnection fails fast in CLOUD and hits real ServerSocket in WIRED`() {
        val probePool = Executors.newFixedThreadPool(2)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { bridgeServer ->
                val port = bridgeServer.localPort
                val serverThread = Thread {
                    bridgeServer.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val body = """{"ok":true,"service":"antigravity-local-bridge","items":[]}"""
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        sock.getOutputStream().flush()
                    }
                }.apply { isDaemon = true; start() }

                val clock = MultiplexerClock { System.currentTimeMillis() }
                var allowWired = false
                val transport = object : BridgeProbeTransport {
                    override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                        return if (allowWired && host == "127.0.0.1") {
                            BridgeProbeOutcome.Success(BridgePingMetrics(1L, 0, 0L, 0L))
                        } else {
                            BridgeProbeOutcome.HardFailure("offline")
                        }
                    }

                    override fun discoverUdpHosts(timeoutMs: Int): List<String> = emptyList()

                    override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                        BridgeSocketAttempt.Failed(true, "unused")

                    override fun executeBridgeHttpGet(
                        host: String,
                        port: Int,
                        path: String,
                        bindWifiNet: Boolean,
                        timeoutMs: Int
                    ): HttpResult {
                        val url = java.net.URL("http://$host:$port$path")
                        val conn = (url.openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection).apply {
                            connectTimeout = timeoutMs
                            readTimeout = timeoutMs
                        }
                        val code = conn.responseCode
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        return HttpResult(code in 200..299, code, body, latencyMs = 1L)
                    }
                }

                val machine = LinkStateMachine(
                    clock = clock,
                    probePool = probePool,
                    probeCoordExecutor = probeCoord,
                    bytesCounter = AtomicLong(0L),
                    onSnapshotPublished = {},
                    transportProvider = { transport },
                    envProvider = { NetworkEnvironmentSnapshot(false, null, true) },
                    savedHintProvider = { null },
                    bridgePort = port
                )

                // CLOUD mode fails fast without touching network
                val cloudRes = machine.openBridgeHttpConnection(null, "/api/conversations")
                assertFalse(cloudRes.ok)
                assertEquals(503, cloudRes.statusCode)

                // WIRED mode reaches embedded ServerSocket
                allowWired = true
                machine.refreshLinkStateSync(null, null)
                val wiredRes = machine.openBridgeHttpConnection(null, "/api/conversations")
                assertTrue(wiredRes.ok)
                assertEquals(200, wiredRes.statusCode)
                assertTrue(wiredRes.body.contains("antigravity-local-bridge"))
                serverThread.join(1000)
            }
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `LoopbackRelayServer returns HTTP 502 on direct fallback failures and relays CONNECT echo`() {
        val workerPool = Executors.newCachedThreadPool()
        val savedHostProbeCount = AtomicInteger(0)
        val probePool = Executors.newFixedThreadPool(2)
        val probeCoord = Executors.newSingleThreadExecutor()

        // Bind & immediately close a port to get a guaranteed closed port
        val closedPort = ServerSocket(0).use { it.localPort }

        val machine = LinkStateMachine(
            clock = MultiplexerClock { System.currentTimeMillis() },
            probePool = probePool,
            probeCoordExecutor = probeCoord,
            bytesCounter = AtomicLong(0L),
            onSnapshotPublished = {},
            transportProvider = {
                object : BridgeProbeTransport {
                    override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome =
                        BridgeProbeOutcome.HardFailure("cloud")

                    override fun discoverUdpHosts(timeoutMs: Int): List<String> = emptyList()

                    override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt {
                        savedHostProbeCount.incrementAndGet()
                        return BridgeSocketAttempt.Failed(true, "should_not_be_called_in_cloud")
                    }

                    override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                        HttpResult(false, 503, "")
                }
            },
            envProvider = { NetworkEnvironmentSnapshot(false, null, true) },
            savedHintProvider = { "http://192.168.8.101:8765" }
        )

        val relay = LoopbackRelayServer(
            workerPool = workerPool,
            bytesCounter = AtomicLong(0L),
            openBridgeSocket = { ctx, hint -> machine.openAvailableBridgeSocket(ctx, hint) }
        )

        try {
            val started = CountDownLatch(1)
            val registrar = object : ProxyOverrideRegistrar {
                override fun setProxyOverride(port: Int, onComplete: () -> Unit) = onComplete()
                override fun clearProxyOverride() {}
            }
            relay.startAsync(null, registrar) { started.countDown() }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            val proxyPort = relay.localRelayPort

            // 1. Direct HTTP to closed port -> HTTP/1.1 502 Bad Gateway (and savedHost NOT probed in CLOUD mode!)
            Socket().use { client ->
                client.soTimeout = 2000
                client.connect(InetSocketAddress("127.0.0.1", proxyPort), 1000)
                client.getOutputStream().write("GET http://127.0.0.1:$closedPort/test HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                val resp = client.getInputStream().bufferedReader().readText()
                assertTrue("Expected 502 Bad Gateway, got: $resp", resp.startsWith("HTTP/1.1 502 Bad Gateway"))
            }
            assertEquals(0, savedHostProbeCount.get())

            // 2. Direct CONNECT to closed port -> HTTP/1.1 502 Bad Gateway
            Socket().use { client ->
                client.soTimeout = 2000
                client.connect(InetSocketAddress("127.0.0.1", proxyPort), 1000)
                client.getOutputStream().write("CONNECT 127.0.0.1:$closedPort HTTP/1.1\r\nHost: 127.0.0.1:$closedPort\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                val resp = client.getInputStream().bufferedReader().readText()
                assertTrue("Expected 502 Bad Gateway, got: $resp", resp.startsWith("HTTP/1.1 502 Bad Gateway"))
            }

            // 3. Direct CONNECT to live echo ServerSocket -> 200 Connection Established + full-duplex relay
            ServerSocket(0).use { echoServer ->
                val echoPort = echoServer.localPort
                val echoThread = Thread {
                    echoServer.accept().use { peer ->
                        val buf = ByteArray(64)
                        val n = peer.getInputStream().read(buf)
                        if (n > 0) {
                            peer.getOutputStream().write(buf, 0, n)
                            peer.getOutputStream().flush()
                        }
                    }
                }.apply { isDaemon = true; start() }

                Socket().use { client ->
                    client.soTimeout = 2000
                    client.connect(InetSocketAddress("127.0.0.1", proxyPort), 1000)
                    client.getOutputStream().write("CONNECT 127.0.0.1:$echoPort HTTP/1.1\r\nHost: 127.0.0.1:$echoPort\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                    val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                    val statusLine = reader.readLine()
                    assertEquals("HTTP/1.1 200 Connection Established", statusLine)
                    reader.readLine() // blank line
                    client.getOutputStream().write("PING\n".toByteArray())
                    client.getOutputStream().flush()
                    assertEquals("PING", reader.readLine())
                }
                echoThread.join(1000)
            }
        } finally {
            relay.stop(null)
            workerPool.shutdownNow()
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `LinkStatusBadgeView formatBadgeState renders all 5 states with expected colors and traffic`() {
        val wired = LinkStatusBadgeView.formatBadgeState(
            LinkSnapshot(LinkKind.WIRED, "127.0.0.1", rttMs = 2L, speedBps = 2L * 1024L * 1024L)
        )
        assertEquals("🟢 有线 2ms · 2.0MB/s", wired.text)
        assertEquals("#22C55E", wired.strokeHex)

        val wireless = LinkStatusBadgeView.formatBadgeState(
            LinkSnapshot(LinkKind.WIRELESS, "192.168.8.101", rttMs = 8L, speedBps = 4096L)
        )
        assertEquals("🟢 无线 8ms · 4KB/s", wireless.text)
        assertEquals("#22C55E", wireless.strokeHex)

        val remote = LinkStatusBadgeView.formatBadgeState(
            LinkSnapshot(LinkKind.REMOTE_LAN, "10.8.0.2", rttMs = 18L, activeTunnels = 3)
        )
        assertEquals("🟢 组网 18ms · 3路", remote.text)
        assertEquals("#10B981", remote.strokeHex)

        val cloud = LinkStatusBadgeView.formatBadgeState(LinkSnapshot(LinkKind.CLOUD, "", null))
        assertEquals("🔵 云端直连", cloud.text)
        assertEquals("#38BDF8", cloud.strokeHex)

        val offline = LinkStatusBadgeView.formatBadgeState(LinkSnapshot(LinkKind.OFFLINE, "", null))
        assertEquals("🔴 网络断开", offline.text)
        assertEquals("#EF4444", offline.strokeHex)
    }

    @Test
    fun `startAsync fires onReady once via timeout fallback when ProxyOverrideRegistrar stalls`() {
        val workerPool = Executors.newCachedThreadPool()
        val relay = LoopbackRelayServer(workerPool, AtomicLong(0L), { _, _ -> null })
        try {
            val readyCount = AtomicInteger(0)
            val readyLatch = CountDownLatch(1)
            val stalledRegistrar = object : ProxyOverrideRegistrar {
                override fun setProxyOverride(port: Int, onComplete: () -> Unit) {
                    // Never invokes onComplete()
                }
                override fun clearProxyOverride() {}
            }

            relay.startAsync(
                context = null,
                proxyRegistrar = stalledRegistrar,
                timeoutFallbackMs = 120L,
                onReady = {
                    readyCount.incrementAndGet()
                    readyLatch.countDown()
                }
            )
            assertTrue("Timeout fallback should invoke onReady", readyLatch.await(1, TimeUnit.SECONDS))
            Thread.sleep(60)
            assertEquals(1, readyCount.get())
        } finally {
            relay.stop(null)
            workerPool.shutdownNow()
        }
    }

    @Test
    fun `openAvailableBridgeSocket hands over from WIRED to saved LAN host and onNetworkChanged drops lost wifi`() {
        val probePool = Executors.newFixedThreadPool(2)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { lanBridge ->
                val lanPort = lanBridge.localPort
                val acceptedLatch = CountDownLatch(1)
                val serverThread = Thread {
                    lanBridge.accept().use { acceptedLatch.countDown() }
                }.apply { isDaemon = true; start() }

                var wiredAlive = true
                var hasWifi = true
                val transport = object : BridgeProbeTransport {
                    override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                        return if (host == "127.0.0.1" && wiredAlive) {
                            BridgeProbeOutcome.Success(BridgePingMetrics(1L, 0, 0L, 0L))
                        } else {
                            BridgeProbeOutcome.HardFailure("unreachable")
                        }
                    }

                    override fun discoverUdpHosts(timeoutMs: Int): List<String> = emptyList()

                    override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt {
                        return if (host == "192.168.8.101") {
                            val s = Socket()
                            s.connect(InetSocketAddress("127.0.0.1", lanPort), 1000)
                            BridgeSocketAttempt.Connected(s)
                        } else {
                            BridgeSocketAttempt.Failed(true, "usb_unplugged")
                        }
                    }

                    override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                        HttpResult(false, 503, "")
                }

                val machine = LinkStateMachine(
                    clock = MultiplexerClock { System.currentTimeMillis() },
                    probePool = probePool,
                    probeCoordExecutor = probeCoord,
                    bytesCounter = AtomicLong(0L),
                    onSnapshotPublished = {},
                    transportProvider = { transport },
                    envProvider = { NetworkEnvironmentSnapshot(hasWifi, if (hasWifi) "wlan0" else null, true) },
                    savedHintProvider = { "http://192.168.8.101:$lanPort" },
                    bridgePort = lanPort
                )

                assertEquals(LinkKind.WIRED, machine.refreshLinkStateSync(null, null).kind)
                wiredAlive = false
                val handedOver = machine.openAvailableBridgeSocket(null, "http://192.168.8.101:$lanPort")
                assertNotNull(handedOver)
                handedOver?.close()
                assertTrue(acceptedLatch.await(1, TimeUnit.SECONDS))
                assertEquals(LinkKind.WIRELESS, machine.activeLinkKind)
                assertEquals("192.168.8.101", machine.activePcHost)

                // Losing physical Wi-Fi drops WIRELESS immediately on onNetworkChanged
                hasWifi = false
                machine.onNetworkChanged(null, null)
                assertEquals(LinkKind.CLOUD, machine.activeLinkKind)
                assertNull(machine.activePcHost)
                serverThread.join(1000)
            }
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `selectBestNetworkCandidateIndex rejects utun wg and tailscale interfaces`() {
        val idx = LocalChannelMultiplexer.selectBestNetworkCandidateIndex(
            listOf(
                NetworkCandidate("utun3", hasNotVpnCap = true, isWifi = true, isEthernet = false, hasNonLoopbackIpv4 = true),
                NetworkCandidate("wg0", hasNotVpnCap = true, isWifi = true, isEthernet = false, hasNonLoopbackIpv4 = true),
                NetworkCandidate("tailscale0", hasNotVpnCap = true, isWifi = false, isEthernet = true, hasNonLoopbackIpv4 = true)
            )
        )
        assertEquals(-1, idx)
    }

    @Test
    fun `parseBridgePingMetrics rejects HTML 200 header-only mention and 404 reason-phrase spoofing`() {
        val html200 = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n<html>antigravity-local-bridge</html>"
        assertNull(LocalChannelMultiplexer.parseBridgePingMetrics(html200, 5L))

        val headerOnly = "HTTP/1.1 200 OK\r\nX-Bridge: \"service\":\"antigravity-local-bridge\"\r\n\r\n{}"
        assertNull(LocalChannelMultiplexer.parseBridgePingMetrics(headerOnly, 5L))

        val fake200InReason = "HTTP/1.1 404 200-OK\r\nContent-Type: application/json\r\n\r\n{\"service\":\"antigravity-local-bridge\"}"
        assertNull(LocalChannelMultiplexer.parseBridgePingMetrics(fake200InReason, 5L))

        val valid = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"ok\":true,\"service\":\"antigravity-local-bridge\",\"traffic\":{\"activeTunnels\":1,\"totalBytes\":42,\"speedBps\":100}}"
        val metrics = LocalChannelMultiplexer.parseBridgePingMetrics(valid, 5L)
        assertNotNull(metrics)
        assertEquals(1, metrics!!.activeTunnels)
    }

    @Test
    fun `readBoundedHttpResponse terminates immediately on chunked keep-alive stream without EOF`() {
        val pipedIn = PipedInputStream()
        val pipedOut = PipedOutputStream(pipedIn)
        val writerThread = Thread {
            val part1 = """{"ok":true,"service":"""
            val part2 = """"antigravity-local-bridge","traffic":{"activeTunnels":2,"totalBytes":512,"speedBps":128}}"""
            val payload = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\n\r\n" +
                "${part1.toByteArray().size.toString(16)}\r\n$part1\r\n" +
                "${part2.toByteArray().size.toString(16)}\r\n$part2\r\n" +
                "0\r\n\r\n"
            pipedOut.write(payload.toByteArray(Charsets.UTF_8))
            pipedOut.flush()
            // Intentionally keep stream open without closing to verify no EOF block
            try {
                Thread.sleep(2000L)
            } catch (_: InterruptedException) {
            } finally {
                try { pipedOut.close() } catch (_: Exception) {}
            }
        }.apply { isDaemon = true; start() }

        val t0 = System.nanoTime()
        val raw = LocalChannelMultiplexer.readBoundedHttpResponse(pipedIn)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected immediate return on 0-chunk without waiting for EOF, took ${elapsedMs}ms", elapsedMs < 800L)
        val metrics = LocalChannelMultiplexer.parseBridgePingMetrics(raw, 4L)
        assertNotNull(metrics)
        assertEquals(2, metrics!!.activeTunnels)
        writerThread.interrupt()
    }

    @Test
    fun `LinkStateMachine avoids head-of-line blocking with 6 stalled higher-ranked IPs and fast REMOTE_LAN`() {
        val probePool = Executors.newFixedThreadPool(16)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            val stalledHosts = listOf(
                "192.168.56.1",
                "192.168.111.1",
                "192.168.137.1",
                "172.17.0.1",
                "172.24.16.1",
                "100.64.1.9"
            )
            val transport = object : BridgeProbeTransport {
                override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                    return when {
                        host in stalledHosts -> {
                            try { Thread.sleep(1800L) } catch (_: InterruptedException) {}
                            BridgeProbeOutcome.Timeout
                        }
                        host == "10.8.0.5" && !bindWifiNet -> {
                            Thread.sleep(5L)
                            BridgeProbeOutcome.Success(BridgePingMetrics(5L, 1, 10L, 20L))
                        }
                        host == "10.8.0.5" && bindWifiNet -> {
                            try { Thread.sleep(1800L) } catch (_: InterruptedException) {}
                            BridgeProbeOutcome.Timeout
                        }
                        else -> BridgeProbeOutcome.HardFailure("unreachable")
                    }
                }

                override fun discoverUdpHosts(timeoutMs: Int): List<String> =
                    stalledHosts.map { "http://$it:8765" } + "http://10.8.0.5:8765"

                override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                    BridgeSocketAttempt.Failed(true, "unused")

                override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                    HttpResult(false, 503, "")
            }

            val machine = LinkStateMachine(
                clock = MultiplexerClock { System.currentTimeMillis() },
                probePool = probePool,
                probeCoordExecutor = probeCoord,
                bytesCounter = AtomicLong(0L),
                onSnapshotPublished = {},
                transportProvider = { transport },
                envProvider = { NetworkEnvironmentSnapshot(true, "wlan0", true, listOf("192.168.56")) },
                savedHintProvider = { "http://192.168.56.1:8765" }
            )

            val t0 = System.nanoTime()
            val snap = machine.refreshLinkStateSync(null, "http://192.168.56.1:8765")
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals(LinkKind.REMOTE_LAN, snap.kind)
            assertEquals("10.8.0.5", snap.endpointHost)
            assertTrue("Expected <1000ms without head-of-line blocking, took ${elapsedMs}ms", elapsedMs < 1000L)
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `onPhysicalWifiLost during in-flight refresh prevents WIRELESS split-brain resurrection`() {
        val probePool = Executors.newFixedThreadPool(4)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            val blockFastPath = AtomicBoolean(false)
            val enteredFastPath = CountDownLatch(1)
            val allowFastPathReturn = CountDownLatch(1)
            val publishedKinds = CopyOnWriteArrayList<LinkKind>()
            val hasWifi = AtomicBoolean(true)
            val isOnline = AtomicBoolean(true)

            val transport = object : BridgeProbeTransport {
                override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                    if (host == "192.168.8.101" && bindWifiNet) {
                        if (blockFastPath.get()) {
                            enteredFastPath.countDown()
                            allowFastPathReturn.await(2, TimeUnit.SECONDS)
                        }
                        return BridgeProbeOutcome.Success(BridgePingMetrics(4L, 1, 100L, 100L))
                    }
                    return BridgeProbeOutcome.HardFailure("no_usb")
                }

                override fun discoverUdpHosts(timeoutMs: Int): List<String> = emptyList()

                override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                    BridgeSocketAttempt.Failed(true, "unused")

                override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                    HttpResult(false, 503, "")
            }

            val machine = LinkStateMachine(
                clock = MultiplexerClock { System.currentTimeMillis() },
                probePool = probePool,
                probeCoordExecutor = probeCoord,
                bytesCounter = AtomicLong(0L),
                onSnapshotPublished = { snap ->
                    assertFalse("Published WIRELESS with null/blank host", snap.kind == LinkKind.WIRELESS && snap.bridgeHost.isNullOrBlank())
                    publishedKinds.add(snap.kind)
                },
                transportProvider = { transport },
                envProvider = { NetworkEnvironmentSnapshot(hasWifi.get(), if (hasWifi.get()) "wlan0" else null, isOnline.get()) },
                savedHintProvider = { "http://192.168.8.101:8765" }
            )

            // 1. Establish initial WIRELESS lock
            assertEquals(LinkKind.WIRELESS, machine.refreshLinkStateSync(null, "http://192.168.8.101:8765").kind)

            // 2. Race onPhysicalWifiLost() against in-flight fast-path probeSingleCandidate
            blockFastPath.set(true)
            val fastPathDone = CountDownLatch(1)
            val tFastPath = Thread {
                machine.refreshLinkStateSync(null, "http://192.168.8.101:8765")
                fastPathDone.countDown()
            }.apply { isDaemon = true; start() }

            assertTrue(enteredFastPath.await(1, TimeUnit.SECONDS))
            hasWifi.set(false)
            isOnline.set(true)
            machine.onPhysicalWifiLost()
            assertEquals(LinkKind.CLOUD, machine.activeLinkKind)
            assertNull(machine.activePcHost)
            allowFastPathReturn.countDown()
            assertTrue(fastPathDone.await(1, TimeUnit.SECONDS))
            tFastPath.join(1000)

            assertEquals(LinkKind.CLOUD, machine.activeLinkKind)
            assertNull(machine.activePcHost)
            assertEquals(LinkKind.CLOUD, publishedKinds.last())
            assertEquals(1, publishedKinds.count { it == LinkKind.WIRELESS })

            // 3. Also verify OFFLINE when isOnline == false on onPhysicalWifiLost
            blockFastPath.set(false)
            hasWifi.set(true)
            isOnline.set(false)
            assertEquals(LinkKind.WIRELESS, machine.refreshLinkStateSync(null, "http://192.168.8.101:8765").kind)
            hasWifi.set(false)
            machine.onPhysicalWifiLost()
            assertEquals(LinkKind.OFFLINE, machine.activeLinkKind)
            assertNull(machine.activePcHost)
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `LoopbackRelayServer rejects invalid non-numeric ports with 502 and 0 directSocketFactory calls`() {
        val workerPool = Executors.newCachedThreadPool()
        val directFactoryCalls = AtomicInteger(0)
        val relay = LoopbackRelayServer(
            workerPool = workerPool,
            bytesCounter = AtomicLong(0L),
            openBridgeSocket = { _, _ -> null },
            directSocketFactory = { host, port, timeoutMs ->
                directFactoryCalls.incrementAndGet()
                Socket().apply { connect(InetSocketAddress(host, port), timeoutMs) }
            }
        )
        try {
            val started = CountDownLatch(1)
            val registrar = object : ProxyOverrideRegistrar {
                override fun setProxyOverride(port: Int, onComplete: () -> Unit) = onComplete()
                override fun clearProxyOverride() {}
            }
            relay.startAsync(null, registrar) { started.countDown() }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            val proxyPort = relay.localRelayPort

            listOf("127.0.0.1:abc", "127.0.0.1:", "127.0.0.1:-1", "127.0.0.1:99999").forEach { badAuthority ->
                Socket().use { client ->
                    client.soTimeout = 2000
                    client.connect(InetSocketAddress("127.0.0.1", proxyPort), 1000)
                    client.getOutputStream().write("CONNECT $badAuthority HTTP/1.1\r\nHost: $badAuthority\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                    val resp = client.getInputStream().bufferedReader().readText()
                    assertTrue("Expected 502 for $badAuthority, got: $resp", resp.startsWith("HTTP/1.1 502 Bad Gateway"))
                }
            }
            assertEquals(0, directFactoryCalls.get())
        } finally {
            relay.stop(null)
            workerPool.shutdownNow()
        }
    }

    @Test
    fun `openBridgeHttpConnection invalidates active host synchronously on 503 failure`() {
        val probePool = Executors.newFixedThreadPool(2)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            val transport = object : BridgeProbeTransport {
                override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome =
                    if (host == "127.0.0.1") BridgeProbeOutcome.Success(BridgePingMetrics(1L, 0, 0L, 0L))
                    else BridgeProbeOutcome.HardFailure("offline")

                override fun discoverUdpHosts(timeoutMs: Int): List<String> = emptyList()

                override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                    BridgeSocketAttempt.Failed(true, "unused")

                override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                    HttpResult(false, 503, """{"ok":false,"fallback":"cloud"}""", error = "ECONNREFUSED")
            }

            val machine = LinkStateMachine(
                clock = MultiplexerClock { System.currentTimeMillis() },
                probePool = probePool,
                probeCoordExecutor = probeCoord,
                bytesCounter = AtomicLong(0L),
                onSnapshotPublished = {},
                transportProvider = { transport },
                envProvider = { NetworkEnvironmentSnapshot(false, null, true) },
                savedHintProvider = { null }
            )

            assertEquals(LinkKind.WIRED, machine.refreshLinkStateSync(null, null).kind)
            assertEquals("127.0.0.1", machine.activePcHost)

            val res = machine.openBridgeHttpConnection(null, "/api/conversations")
            assertFalse(res.ok)
            assertEquals(503, res.statusCode)
            assertEquals(LinkKind.CLOUD, machine.activeLinkKind)
            assertNull(machine.activePcHost)
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `LoopbackRelayServer handles uppercase HTTP scheme in direct fallback`() {
        val workerPool = Executors.newCachedThreadPool()
        val relay = LoopbackRelayServer(
            workerPool = workerPool,
            bytesCounter = AtomicLong(0L),
            openBridgeSocket = { _, _ -> null }
        )
        try {
            ServerSocket(0).use { targetServer ->
                val targetPort = targetServer.localPort
                val serverThread = Thread {
                    targetServer.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val reqLine = reader.readLine()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val body = if (reqLine == "GET /ping HTTP/1.1") """{"ok":true}""" else """{"ok":false}"""
                        val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        sock.getOutputStream().flush()
                    }
                }.apply { isDaemon = true; start() }

                val started = CountDownLatch(1)
                val registrar = object : ProxyOverrideRegistrar {
                    override fun setProxyOverride(port: Int, onComplete: () -> Unit) = onComplete()
                    override fun clearProxyOverride() {}
                }
                relay.startAsync(null, registrar) { started.countDown() }
                assertTrue(started.await(1, TimeUnit.SECONDS))

                Socket().use { client ->
                    client.soTimeout = 2000
                    client.connect(InetSocketAddress("127.0.0.1", relay.localRelayPort), 1000)
                    client.getOutputStream().write("GET HTTP://127.0.0.1:$targetPort/ping HTTP/1.1\r\nHost: 127.0.0.1:$targetPort\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                    val resp = client.getInputStream().bufferedReader().readText()
                    assertTrue("Expected 200 OK, got: $resp", resp.startsWith("HTTP/1.1 200 OK"))
                    assertTrue("Expected JSON body, got: $resp", resp.contains("""{"ok":true}"""))
                }
                serverThread.join(1000)
            }
        } finally {
            relay.stop(null)
            workerPool.shutdownNow()
        }
    }

    @Test
    fun `openAvailableBridgeSocket aborts WIRED to WIRELESS handover when wifiEpoch advances mid-handover`() {
        val probePool = Executors.newFixedThreadPool(2)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { lanBridge ->
                val lanPort = lanBridge.localPort
                val acceptedSockets = CopyOnWriteArrayList<Socket>()
                val serverThread = Thread {
                    try {
                        lanBridge.accept().also { acceptedSockets.add(it) }
                    } catch (_: Exception) {
                    }
                }.apply { isDaemon = true; start() }

                val hasWifi = AtomicBoolean(true)
                val wiredAlive = AtomicBoolean(true)
                var machineRef: LinkStateMachine? = null

                val transport = object : BridgeProbeTransport {
                    override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                        return if (host == "127.0.0.1" && wiredAlive.get()) {
                            BridgeProbeOutcome.Success(BridgePingMetrics(1L, 0, 0L, 0L))
                        } else {
                            BridgeProbeOutcome.HardFailure("offline")
                        }
                    }

                    override fun discoverUdpHosts(timeoutMs: Int): List<String> = emptyList()

                    override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt {
                        if (host == "192.168.8.101") {
                            val s = Socket()
                            s.connect(InetSocketAddress("127.0.0.1", lanPort), 1000)
                            // Simulate Wi-Fi epoch bump mid-handover while still WIRED (even if Wi-Fi flap restored hasWifi)
                            machineRef?.onPhysicalWifiLost()
                            return BridgeSocketAttempt.Connected(s)
                        }
                        return BridgeSocketAttempt.Failed(isHardFailure = true, reason = "usb_unplugged")
                    }

                    override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                        HttpResult(false, 503, "")
                }

                val machine = LinkStateMachine(
                    clock = MultiplexerClock { System.currentTimeMillis() },
                    probePool = probePool,
                    probeCoordExecutor = probeCoord,
                    bytesCounter = AtomicLong(0L),
                    onSnapshotPublished = {},
                    transportProvider = { transport },
                    envProvider = { NetworkEnvironmentSnapshot(hasWifi.get(), if (hasWifi.get()) "wlan0" else null, true) },
                    savedHintProvider = { "http://192.168.8.101:$lanPort" },
                    bridgePort = lanPort
                )
                machineRef = machine

                assertEquals(LinkKind.WIRED, machine.refreshLinkStateSync(null, null).kind)
                wiredAlive.set(false)

                val handedOver = machine.openAvailableBridgeSocket(null, "http://192.168.8.101:$lanPort")
                assertNull("Expected handover aborted when wifiEpoch changed", handedOver)
                assertEquals(LinkKind.CLOUD, machine.activeLinkKind)
                assertNull(machine.activePcHost)
                serverThread.join(1000)
                acceptedSockets.forEach { try { it.close() } catch (_: Exception) {} }
            }
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `T5-MUX-01 REMOTE_LAN tolerates 2 transient timeouts on default route even when wlan0 returns HardFailure`() {
        val probePool = Executors.newFixedThreadPool(4)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            val defaultSuccess = AtomicBoolean(true)
            val transport = object : BridgeProbeTransport {
                override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                    return when {
                        host == "10.8.0.5" && bindWifiNet -> BridgeProbeOutcome.HardFailure("ENETUNREACH")
                        host == "10.8.0.5" && !bindWifiNet -> {
                            if (defaultSuccess.get()) {
                                BridgeProbeOutcome.Success(BridgePingMetrics(5L, 1, 100L, 100L))
                            } else {
                                BridgeProbeOutcome.Timeout
                            }
                        }
                        else -> BridgeProbeOutcome.HardFailure("unreachable")
                    }
                }

                override fun discoverUdpHosts(timeoutMs: Int): List<String> = listOf("http://10.8.0.5:8765")
                override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                    BridgeSocketAttempt.Failed(true, "unused")
                override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                    HttpResult(false, 503, "")
            }

            val machine = LinkStateMachine(
                clock = MultiplexerClock { System.currentTimeMillis() },
                probePool = probePool,
                probeCoordExecutor = probeCoord,
                bytesCounter = AtomicLong(0L),
                onSnapshotPublished = {},
                transportProvider = { transport },
                envProvider = { NetworkEnvironmentSnapshot(true, "wlan0", true) },
                savedHintProvider = { null }
            )

            val initSnap = machine.refreshLinkStateSync(null, null)
            assertEquals(LinkKind.REMOTE_LAN, initSnap.kind)
            assertNull("default-route REMOTE_LAN should not set wifiInterface", initSnap.wifiInterface)

            defaultSuccess.set(false)
            // Miss 1 and Miss 2 must hold REMOTE_LAN; Miss 3 drops to CLOUD
            assertEquals(LinkKind.REMOTE_LAN, machine.refreshLinkStateSync(null, null).kind)
            assertEquals(LinkKind.REMOTE_LAN, machine.refreshLinkStateSync(null, null).kind)
            assertEquals(LinkKind.CLOUD, machine.refreshLinkStateSync(null, null).kind)
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `T5-MUX-02 LinkStateMachine upgrades from REMOTE_LAN to WIRELESS when home Wi-Fi bridge becomes reachable`() {
        val probePool = Executors.newFixedThreadPool(8)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            val lanReachable = AtomicBoolean(false)
            val transport = object : BridgeProbeTransport {
                override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                    return when {
                        host == "192.168.8.101" && bindWifiNet && lanReachable.get() ->
                            BridgeProbeOutcome.Success(BridgePingMetrics(3L, 1, 200L, 200L))
                        host == "10.8.0.5" && !bindWifiNet ->
                            BridgeProbeOutcome.Success(BridgePingMetrics(12L, 1, 100L, 100L))
                        else -> BridgeProbeOutcome.HardFailure("unreachable")
                    }
                }

                override fun discoverUdpHosts(timeoutMs: Int): List<String> = listOf("http://10.8.0.5:8765")
                override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                    BridgeSocketAttempt.Failed(true, "unused")
                override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                    HttpResult(false, 503, "")
            }

            val machine = LinkStateMachine(
                clock = MultiplexerClock { System.currentTimeMillis() },
                probePool = probePool,
                probeCoordExecutor = probeCoord,
                bytesCounter = AtomicLong(0L),
                onSnapshotPublished = {},
                transportProvider = { transport },
                envProvider = { NetworkEnvironmentSnapshot(true, "wlan0", true, listOf("192.168.8")) },
                savedHintProvider = { "http://192.168.8.101:8765" }
            )

            assertEquals(LinkKind.REMOTE_LAN, machine.refreshLinkStateSync(null, "http://192.168.8.101:8765").kind)
            lanReachable.set(true)
            val upgraded = machine.refreshLinkStateSync(null, "http://192.168.8.101:8765")
            assertEquals(LinkKind.WIRELESS, upgraded.kind)
            assertEquals("192.168.8.101", upgraded.endpointHost)
            assertEquals("wlan0", upgraded.wifiInterface)
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `T5-MUX-03 LoopbackRelayServer closes upstreamBridge on write error and openBridgeHttpConnection never sees torn state`() {
        val workerPool = Executors.newCachedThreadPool()
        val probePool = Executors.newFixedThreadPool(4)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            // 1. Verify upstreamBridge is closed cleanly if write fails immediately after accept
            val closedFlag = AtomicBoolean(false)
            val brokenUpstream = object : Socket() {
                override fun getOutputStream(): java.io.OutputStream = object : java.io.OutputStream() {
                    override fun write(b: Int) = throw java.io.IOException("broken pipe")
                    override fun write(b: ByteArray, off: Int, len: Int) = throw java.io.IOException("broken pipe")
                }

                override fun close() {
                    closedFlag.set(true)
                    super.close()
                }
            }
            val relay = LoopbackRelayServer(
                workerPool = workerPool,
                bytesCounter = AtomicLong(0L),
                openBridgeSocket = { _, _ -> brokenUpstream }
            )
            val started = CountDownLatch(1)
            val registrar = object : ProxyOverrideRegistrar {
                override fun setProxyOverride(port: Int, onComplete: () -> Unit) = onComplete()
                override fun clearProxyOverride() {}
            }
            relay.startAsync(null, registrar) { started.countDown() }
            assertTrue(started.await(1, TimeUnit.SECONDS))

            try {
                Socket().use { client ->
                    client.soTimeout = 2000
                    client.connect(InetSocketAddress("127.0.0.1", relay.localRelayPort), 1000)
                    client.getOutputStream().write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                    client.getInputStream().read()
                }
            } catch (_: Exception) {}
            Thread.sleep(100)
            assertTrue("Expected broken upstreamBridge socket to be closed", closedFlag.get())
            relay.stop(null)

            // 2. Verify concurrent refreshLinkStateSync + openBridgeHttpConnection never sees torn (kind, host)
            val observedPairs = CopyOnWriteArrayList<Pair<LinkKind, String>>()
            val transport = object : BridgeProbeTransport {
                override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                    return if (host == "127.0.0.1") {
                        BridgeProbeOutcome.Success(BridgePingMetrics(1L, 0, 0L, 0L))
                    } else {
                        BridgeProbeOutcome.HardFailure("no")
                    }
                }
                override fun discoverUdpHosts(timeoutMs: Int): List<String> = emptyList()
                override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                    BridgeSocketAttempt.Failed(true, "unused")
                override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult {
                    observedPairs.add((if (host == "127.0.0.1") LinkKind.WIRED else LinkKind.WIRELESS) to host)
                    return HttpResult(true, 200, """{"ok":true}""")
                }
            }
            val machine = LinkStateMachine(
                clock = MultiplexerClock { System.currentTimeMillis() },
                probePool = probePool,
                probeCoordExecutor = probeCoord,
                bytesCounter = AtomicLong(0L),
                onSnapshotPublished = {},
                transportProvider = { transport },
                envProvider = { NetworkEnvironmentSnapshot(true, "wlan0", true) },
                savedHintProvider = { null }
            )
            val tRefresh = Thread {
                for (i in 0 until 20) {
                    if (i % 2 == 0) machine.refreshLinkStateSync(null, null) else machine.resetToCloud(null)
                }
            }
            val tRead = Thread {
                for (i in 0 until 40) {
                    machine.openBridgeHttpConnection(null, "/api/ping")
                }
            }
            tRefresh.start()
            tRead.start()
            tRefresh.join(2000)
            tRead.join(2000)
            assertTrue(observedPairs.all { (k, h) -> (k == LinkKind.WIRED && h == "127.0.0.1") || (k != LinkKind.WIRED && h.isNotBlank()) })
        } finally {
            workerPool.shutdownNow()
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }

    @Test
    fun `T5-MUX-04 LinkStateMachine skips self Wi-Fi IP hint and falls back to subnet sweep when UDP is empty`() {
        val probePool = Executors.newFixedThreadPool(4)
        val probeCoord = Executors.newSingleThreadExecutor()
        try {
            val probedSelfIp = AtomicBoolean(false)
            val sweepCalls = AtomicInteger(0)
            val transport = object : BridgeProbeTransport {
                override fun probePing(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeProbeOutcome {
                    if (host == "192.168.8.101") {
                        probedSelfIp.set(true)
                        return BridgeProbeOutcome.Timeout
                    }
                    if (host == "192.168.8.102" && bindWifiNet) {
                        return BridgeProbeOutcome.Success(BridgePingMetrics(4L, 0, 0L, 0L))
                    }
                    return BridgeProbeOutcome.HardFailure("unreachable")
                }

                override fun discoverUdpHosts(timeoutMs: Int): List<String> = emptyList()

                override fun discoverSubnetHosts(
                    activeLanPrefixes: List<String>,
                    skipHosts: Set<String>,
                    port: Int,
                    timeoutMs: Int
                ): List<String> {
                    sweepCalls.incrementAndGet()
                    assertTrue(skipHosts.contains("192.168.8.101"))
                    assertEquals(listOf("192.168.8"), activeLanPrefixes)
                    return listOf("192.168.8.102")
                }

                override fun openBridgeSocket(host: String, port: Int, bindWifiNet: Boolean, timeoutMs: Int): BridgeSocketAttempt =
                    BridgeSocketAttempt.Failed(true, "unused")

                override fun executeBridgeHttpGet(host: String, port: Int, path: String, bindWifiNet: Boolean, timeoutMs: Int): HttpResult =
                    HttpResult(false, 503, "")
            }

            val machine = LinkStateMachine(
                clock = MultiplexerClock { 50_000L },
                probePool = probePool,
                probeCoordExecutor = probeCoord,
                bytesCounter = AtomicLong(0L),
                onSnapshotPublished = {},
                transportProvider = { transport },
                envProvider = {
                    NetworkEnvironmentSnapshot(
                        hasPhysicalWifi = true,
                        wifiInterfaceName = "wlan0",
                        isOnline = true,
                        activeLanPrefixes = listOf("192.168.8"),
                        localWifiIps = setOf("192.168.8.101")
                    )
                },
                savedHintProvider = { "http://192.168.8.101:8765" }
            )

            val snap = machine.refreshLinkStateSync(null, "http://192.168.8.101:8765")
            assertEquals(LinkKind.WIRELESS, snap.kind)
            assertEquals("192.168.8.102", snap.endpointHost)
            assertFalse("Phone must not waste probe on its own Wi-Fi IP", probedSelfIp.get())
            assertEquals(1, sweepCalls.get())
        } finally {
            probePool.shutdownNow()
            probeCoord.shutdownNow()
        }
    }
}
