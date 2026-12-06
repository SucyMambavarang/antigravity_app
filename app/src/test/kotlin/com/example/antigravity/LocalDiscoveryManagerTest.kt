package com.example.antigravity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class LocalDiscoveryManagerTest {

    @Test
    fun `isPrivateOrCgnatIpv4 enforces strict RFC1918 and CGNAT boundaries`() {
        val allowed = listOf(
            "192.168.0.1",
            "192.168.8.101",
            "10.0.0.1",
            "10.255.255.254",
            "172.16.0.1",
            "172.31.255.254",
            "100.64.0.1",
            "100.127.255.254"
        )
        allowed.forEach { ip ->
            assertTrue("Expected $ip to be private/CGNAT", LocalDiscoveryManager.isPrivateOrCgnatIpv4(ip))
            assertTrue("Expected $ip to be private/local", LocalDiscoveryManager.isPrivateOrLocalHost(ip))
        }

        val rejected = listOf(
            null,
            "",
            "127.0.0.1",
            "localhost",
            "169.254.1.10",
            "172.15.255.255",
            "172.32.0.1",
            "172.217.160.14",
            "100.63.255.255",
            "100.128.0.1",
            "192.169.1.1",
            "8.8.8.8",
            "antigravity.google.com"
        )
        rejected.forEach { host ->
            assertFalse("Expected $host NOT to be private/CGNAT IPv4", LocalDiscoveryManager.isPrivateOrCgnatIpv4(host))
        }

        // Loopback & .local still count for isPrivateOrLocalHost
        assertTrue(LocalDiscoveryManager.isPrivateOrLocalHost("127.0.0.1"))
        assertTrue(LocalDiscoveryManager.isPrivateOrLocalHost("localhost"))
        assertTrue(LocalDiscoveryManager.isPrivateOrLocalHost("::1"))
        assertTrue(LocalDiscoveryManager.isPrivateOrLocalHost("workstation.local"))
        assertFalse(LocalDiscoveryManager.isPrivateOrLocalHost("172.15.0.1"))
        assertFalse(LocalDiscoveryManager.isPrivateOrLocalHost("172.32.0.1"))
    }

    @Test
    fun `extractPrivateSubnetPrefixes excludes tun rmnet and loopback and ranks physical LAN first`() {
        val nics = listOf(
            NicDescriptor("tun0", isUp = true, isLoopback = false, ipv4Hosts = listOf("198.18.0.1", "10.0.0.2")),
            NicDescriptor("rmnet_data0", isUp = true, isLoopback = false, ipv4Hosts = listOf("10.45.12.3")),
            NicDescriptor("ccmni0", isUp = true, isLoopback = false, ipv4Hosts = listOf("100.64.10.2")),
            NicDescriptor("lo", isUp = true, isLoopback = true, ipv4Hosts = listOf("127.0.0.1")),
            NicDescriptor("dummy0", isUp = true, isLoopback = false, ipv4Hosts = listOf("192.168.99.2")),
            NicDescriptor("eth0", isUp = true, isLoopback = false, ipv4Hosts = listOf("172.16.5.20")),
            NicDescriptor("wlan0", isUp = true, isLoopback = false, ipv4Hosts = listOf("192.168.8.100")),
            NicDescriptor("wlan1", isUp = false, isLoopback = false, ipv4Hosts = listOf("192.168.50.10"))
        )

        val prefixes = LocalDiscoveryManager.extractPrivateSubnetPrefixes(nics)
        assertEquals(listOf("192.168.8", "172.16.5"), prefixes)
    }

    @Test
    fun `isPhysicalInterfaceCandidate requires NOT_VPN and rejects virtual interfaces`() {
        assertTrue(LocalDiscoveryManager.isPhysicalInterfaceCandidate("wlan0", hasNotVpnCap = true, isWifiOrEthTransport = true))
        assertTrue(LocalDiscoveryManager.isPhysicalInterfaceCandidate("eth0", hasNotVpnCap = true, isWifiOrEthTransport = true))
        assertFalse(LocalDiscoveryManager.isPhysicalInterfaceCandidate("wlan0", hasNotVpnCap = false, isWifiOrEthTransport = true))
        assertFalse(LocalDiscoveryManager.isPhysicalInterfaceCandidate("wlan0", hasNotVpnCap = true, isWifiOrEthTransport = false))
        assertFalse(LocalDiscoveryManager.isPhysicalInterfaceCandidate("tun0", hasNotVpnCap = true, isWifiOrEthTransport = true))
        assertFalse(LocalDiscoveryManager.isPhysicalInterfaceCandidate("rmnet_data0", hasNotVpnCap = true, isWifiOrEthTransport = true))
    }

    @Test
    fun `parseUdpBeaconPayload and rankCandidateIps prioritize loopback then physical LAN 192_168`() {
        val payload = """{"port":8765,"ips":["172.24.16.1","10.8.0.2","192.168.8.101","100.64.1.5","172.17.0.1"]}"""
        val urls = LocalDiscoveryManager.parseUdpBeaconPayload(payload, senderIp = "192.168.8.101")
        assertTrue(urls.isNotEmpty())
        assertEquals("http://192.168.8.101:8765", urls.first())
        assertEquals(urls.size, urls.distinct().size)

        val ranked = LocalDiscoveryManager.rankCandidateIps(
            hosts = listOf("172.24.16.1", "10.8.0.2", "192.168.1.55", "192.168.8.101", "127.0.0.1", "169.254.1.2"),
            preferredHint = "192.168.8.101",
            activeLanPrefixes = listOf("192.168.8")
        )
        assertEquals(
            listOf("127.0.0.1", "192.168.8.101", "192.168.1.55", "10.8.0.2", "172.24.16.1"),
            ranked
        )
    }

    @Test
    fun `classifyChannelStreet maps USB, Wi-Fi LAN, Remote LAN, and Cloud accurately`() {
        assertTrue(LocalDiscoveryManager.classifyChannelStreet("http://127.0.0.1:8765").contains("USB"))
        assertTrue(LocalDiscoveryManager.classifyChannelStreet("http://192.168.8.101:8765").contains("局域网"))
        assertTrue(LocalDiscoveryManager.classifyChannelStreet("http://172.16.4.12:8765").contains("局域网"))
        assertTrue(LocalDiscoveryManager.classifyChannelStreet("http://10.8.0.1:8765").contains("异地组网"))
        assertTrue(LocalDiscoveryManager.classifyChannelStreet("http://100.64.1.2:8765").contains("异地组网"))
        assertTrue(LocalDiscoveryManager.classifyChannelStreet("https://antigravity.google.com/u/1").contains("云端"))
    }

    @Test
    fun `DiscoveryEngine probes candidates in parallel and detects VPN-blocked vs direct bridge`() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val transport = HttpPingTransport { baseUrl, isUsb, useWifiNet, blockedByVpn ->
                when {
                    baseUrl == "http://192.168.8.101:8765" && !useWifiNet -> null // VPN hijacked default route
                    baseUrl == "http://192.168.8.101:8765" && useWifiNet -> DiscoveredEndpoint(
                        url = baseUrl,
                        label = "wifi-bypass",
                        rttMs = 4L,
                        isUsbLoopback = isUsb,
                        isOfficialBridge = true,
                        blockedByVpnTun = blockedByVpn
                    )
                    baseUrl == "http://192.168.8.102:8765" && !useWifiNet -> DiscoveredEndpoint(
                        url = baseUrl,
                        label = "direct",
                        rttMs = 6L,
                        isUsbLoopback = false,
                        isOfficialBridge = true,
                        blockedByVpnTun = false
                    )
                    else -> null
                }
            }
            val engine = DiscoveryEngine(transport, pool)
            val hit = engine.probePreferredLocalUrl(
                savedLocalUrl = "http://192.168.8.101:8765",
                udpCandidateUrls = listOf("http://172.24.16.1:8765", "http://192.168.8.101:8765"),
                hasPhysicalWifi = true,
                activeLanPrefixes = listOf("192.168.8")
            )
            assertNotNull(hit)
            assertEquals("http://192.168.8.101:8765", hit!!.url)
            assertTrue(hit.blockedByVpnTun)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `probeSingleRoute verifies official bridge marker over real loopback ServerSocket`() {
        ServerSocket(0).use { server ->
            val port = server.localPort
            val clockCounter = AtomicLong(100L)
            val thread = Thread {
                // Accept 2 requests: first valid bridge, second non-bridge 200
                repeat(2) { idx ->
                    server.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val body = if (idx == 0) {
                            """{"ok":true,"service":"antigravity-local-bridge","hostname":"DEV-PC"}"""
                        } else {
                            """{"ok":true,"service":"other-http-server"}"""
                        }
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        sock.getOutputStream().flush()
                    }
                }
            }.apply { isDaemon = true; start() }

            val valid = LocalDiscoveryManager.probeSingleRoute(
                baseUrl = "http://127.0.0.1:$port",
                isUsb = true,
                network = null,
                blockedByVpn = false,
                clock = DiscoveryClock { clockCounter.getAndAdd(5L) }
            )
            assertNotNull(valid)
            assertTrue(valid!!.isOfficialBridge)
            assertTrue(valid.label.contains("DEV-PC"))
            assertEquals(5L, valid.rttMs)

            val invalid = LocalDiscoveryManager.probeSingleRoute(
                baseUrl = "http://127.0.0.1:$port",
                isUsb = true,
                network = null,
                blockedByVpn = false,
                clock = DiscoveryClock { clockCounter.getAndAdd(5L) }
            )
            assertNull(invalid)
            thread.join(1000)
        }
    }

    @Test
    fun `OtaUpdateManager shouldBindWifiForOtaHost covers all private and CGNAT CIDRs`() {
        assertTrue(OtaUpdateManager.shouldBindWifiForOtaHost("192.168.8.101"))
        assertTrue(OtaUpdateManager.shouldBindWifiForOtaHost("10.0.0.2"))
        assertTrue(OtaUpdateManager.shouldBindWifiForOtaHost("172.16.1.5"))
        assertTrue(OtaUpdateManager.shouldBindWifiForOtaHost("100.64.0.8"))
        assertFalse(OtaUpdateManager.shouldBindWifiForOtaHost("127.0.0.1"))
        assertFalse(OtaUpdateManager.shouldBindWifiForOtaHost("172.32.0.1"))
    }

    @Test
    fun `utun wg and tailscale interfaces are excluded by all LAN interface filters`() {
        listOf("utun0", "utun3", "wg0", "tailscale0", "tun0", "rmnet_data0").forEach { ifName ->
            assertFalse("Expected $ifName rejected", LocalDiscoveryManager.isAllowedPhysicalLanInterfaceName(ifName))
            assertFalse(
                "Expected $ifName rejected as physical candidate",
                LocalDiscoveryManager.isPhysicalInterfaceCandidate(ifName, hasNotVpnCap = true, isWifiOrEthTransport = true)
            )
        }
        val nics = listOf(
            NicDescriptor("utun3", isUp = true, isLoopback = false, ipv4Hosts = listOf("192.168.99.1", "10.1.2.3")),
            NicDescriptor("wg0", isUp = true, isLoopback = false, ipv4Hosts = listOf("10.8.0.2")),
            NicDescriptor("tailscale0", isUp = true, isLoopback = false, ipv4Hosts = listOf("100.64.0.9")),
            NicDescriptor("wlan0", isUp = true, isLoopback = false, ipv4Hosts = listOf("192.168.8.100"))
        )
        assertEquals(listOf("192.168.8"), LocalDiscoveryManager.extractPrivateSubnetPrefixes(nics))
    }

    @Test
    fun `parseUdpBeaconPayload filters loopback variants and ignores nested JSON shadowing`() {
        val loopbackPayload = """{"port":8765,"ips":["127.0.0.2","LOCALHOST","127.0.0.1:8765","192.168.8.101"]}"""
        val urls1 = LocalDiscoveryManager.parseUdpBeaconPayload(loopbackPayload, senderIp = "127.0.0.2")
        assertEquals(listOf("http://192.168.8.101:8765"), urls1)

        val nestedShadowPayload = """{"meta":{"port":9999,"ips":["10.99.99.99"]},"port":8765,"ips":["192.168.8.101"]}"""
        val urls2 = LocalDiscoveryManager.parseUdpBeaconPayload(nestedShadowPayload, senderIp = "192.168.8.101")
        assertEquals(listOf("http://192.168.8.101:8765"), urls2)

        assertEquals("192.168.8.101", LocalDiscoveryManager.extractHostOnly("HTTP://192.168.8.101:8765/api/ping"))
        assertEquals("192.168.8.102", LocalDiscoveryManager.extractHostOnly("HTTPS://192.168.8.102:8765"))
    }

    @Test
    fun `strict IPv4 octet parsing rejects leading zeros and signed tokens`() {
        listOf("192.168.01.1", "+10.0.0.1", "10.-0.0.1", "172.16.00.1", "192.168.8.101:8765").forEach { host ->
            assertFalse("Expected $host rejected by isPrivateOrCgnatIpv4", LocalDiscoveryManager.isPrivateOrCgnatIpv4(host))
            assertFalse("Expected $host rejected by isPrivateOrLocalHost", LocalDiscoveryManager.isPrivateOrLocalHost(host))
        }
    }

    @Test
    fun `probeSingleRoute rejects HTML 200 mentioning bridge marker`() {
        ServerSocket(0).use { server ->
            val port = server.localPort
            val clockCounter = AtomicLong(100L)
            val served = java.util.concurrent.CountDownLatch(1)
            val thread = Thread {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val html = "<html><body>antigravity-local-bridge</body></html>"
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${html.toByteArray().size}\r\nConnection: close\r\n\r\n$html"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    served.countDown()
                }
            }.apply { isDaemon = true; start() }

            val hit = LocalDiscoveryManager.probeSingleRoute(
                baseUrl = "http://127.0.0.1:$port",
                isUsb = false,
                network = null,
                blockedByVpn = false,
                clock = DiscoveryClock { clockCounter.getAndAdd(5L) }
            )
            assertTrue("Expected server to accept connection and serve HTML 200", served.await(1, java.util.concurrent.TimeUnit.SECONDS))
            assertNull(hit)
            thread.join(1000)
        }
    }

    @Test
    fun `DiscoveryEngine avoids head-of-line blocking when higher-ranked candidates stall`() {
        val pool = Executors.newFixedThreadPool(16)
        try {
            val stalledUrls = setOf(
                "http://192.168.56.1:8765",
                "http://192.168.111.1:8765",
                "http://192.168.137.1:8765",
                "http://172.17.0.1:8765",
                "http://172.24.16.1:8765",
                "http://100.64.1.9:8765"
            )
            val transport = HttpPingTransport { baseUrl, _, useWifiNet, blockedByVpn ->
                when {
                    baseUrl in stalledUrls -> {
                        try {
                            Thread.sleep(1800L)
                        } catch (_: InterruptedException) {
                        }
                        null
                    }
                    baseUrl == "http://10.8.0.5:8765" && !useWifiNet -> {
                        Thread.sleep(5L)
                        DiscoveredEndpoint(
                            url = baseUrl,
                            label = "remote-fast",
                            rttMs = 5L,
                            isUsbLoopback = false,
                            isOfficialBridge = true,
                            blockedByVpnTun = blockedByVpn
                        )
                    }
                    else -> null
                }
            }
            val engine = DiscoveryEngine(transport, pool)
            val t0 = System.nanoTime()
            val hit = engine.probePreferredLocalUrl(
                savedLocalUrl = "http://192.168.56.1:8765",
                udpCandidateUrls = stalledUrls.toList() + "http://10.8.0.5:8765",
                hasPhysicalWifi = true,
                activeLanPrefixes = listOf("192.168.56")
            )
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertNotNull(hit)
            assertEquals("http://10.8.0.5:8765", hit!!.url)
            assertTrue("Expected <1000ms without head-of-line blocking, took ${elapsedMs}ms", elapsedMs < 1000L)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `parseUdpBeaconPayload terminates cleanly on malformed ips array and excludes IPv6 loopback`() {
        assertEquals(emptyList<String>(), LocalDiscoveryManager.parseUdpBeaconPayload("""{"ips":[}""", null))
        assertEquals(
            listOf("http://192.168.8.101:8765"),
            LocalDiscoveryManager.parseUdpBeaconPayload("""{"ips":["192.168.8.101"}""", null)
        )
        assertEquals(
            listOf("http://192.168.8.101:8765"),
            LocalDiscoveryManager.parseUdpBeaconPayload("""{"ips":[,"192.168.8.101",}""", null)
        )
        assertEquals(
            listOf("http://192.168.8.101:8765"),
            LocalDiscoveryManager.parseUdpBeaconPayload(
                """{"port":8765,"ips":["::1","[::1]","127.0.0.1","192.168.8.101"]}""",
                senderIp = "::1"
            )
        )
    }

    @Test
    fun `T5-DISC-01 DiscoveryEngine normalizes schemeless savedLocalUrl before probing`() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val seenUrls = java.util.concurrent.CopyOnWriteArrayList<String>()
            val transport = HttpPingTransport { baseUrl, _, _, _ ->
                seenUrls.add(baseUrl)
                if (baseUrl == "http://192.168.8.101:8765") {
                    DiscoveredEndpoint(
                        url = baseUrl,
                        label = "normalized",
                        rttMs = 3L,
                        isUsbLoopback = false,
                        isOfficialBridge = true,
                        blockedByVpnTun = false
                    )
                } else {
                    null
                }
            }
            val engine = DiscoveryEngine(transport, pool)
            val hit = engine.probePreferredLocalUrl(
                savedLocalUrl = "192.168.8.101:8765",
                udpCandidateUrls = emptyList(),
                hasPhysicalWifi = true,
                activeLanPrefixes = listOf("192.168.8")
            )
            assertNotNull(hit)
            assertEquals("http://192.168.8.101:8765", hit!!.url)
            assertTrue(seenUrls.contains("http://192.168.8.101:8765"))
            assertFalse(seenUrls.any { !it.startsWith("http://") && !it.startsWith("https://") })

            // Also handles host without scheme and without port
            seenUrls.clear()
            val hitNoPort = engine.probePreferredLocalUrl(
                savedLocalUrl = "192.168.8.101",
                udpCandidateUrls = emptyList(),
                hasPhysicalWifi = true,
                activeLanPrefixes = listOf("192.168.8")
            )
            assertNotNull(hitNoPort)
            assertEquals("http://192.168.8.101:8765", hitNoPort!!.url)
        } finally {
            pool.shutdownNow()
        }
    }
}
