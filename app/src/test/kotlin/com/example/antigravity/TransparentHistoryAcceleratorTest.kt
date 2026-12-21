package com.example.antigravity

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TransparentHistoryAcceleratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // Group 1: Virtual Same-Origin Routing (/__agy_local/*)
    // =========================================================================

    @Test
    fun `route ping endpoint preserves path and hits bridge fetcher`() {
        var capturedPath: String? = null
        val result = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/ping",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = true
        ) { path, _ ->
            capturedPath = path
            HttpResult(ok = true, statusCode = 200, body = """{"ok":true,"version":"2.0.0"}""")
        }

        assertEquals("/api/ping", capturedPath)
        assertNotNull(result)
        assertEquals(200, result!!.statusCode)
        assertTrue(result.body.contains("2.0.0"))
    }

    @Test
    fun `route conversations endpoint preserves exact query parameters`() {
        var capturedPath: String? = null
        val result = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/conversations?limit=20&offset=40&q=test%20case",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = true
        ) { path, _ ->
            capturedPath = path
            HttpResult(ok = true, statusCode = 200, body = """{"ok":true,"items":[]}""")
        }

        assertEquals("/api/conversations?limit=20&offset=40&q=test%20case", capturedPath)
        assertEquals(200, result!!.statusCode)
    }

    @Test
    fun `route conversation detail preserves uuid and pagination query`() {
        val convId = "123e4567-e89b-12d3-a456-426614174000"
        var capturedPath: String? = null
        val result = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/conversation/$convId?beforeByte=4096&limitBytes=65536",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = true
        ) { path, _ ->
            capturedPath = path
            HttpResult(ok = true, statusCode = 200, body = """{"ok":true,"id":"$convId","steps":[]}""")
        }

        assertEquals("/api/conversation/$convId?beforeByte=4096&limitBytes=65536", capturedPath)
        assertEquals(200, result!!.statusCode)
    }

    @Test
    fun `options preflight returns 204 with cors headers without hitting bridge`() {
        var called = false
        val result = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/conversations",
            method = "OPTIONS",
            isForMainFrame = false,
            bridgeConnected = false
        ) { _, _ ->
            called = true
            HttpResult(ok = true, statusCode = 200, body = "{}")
        }

        assertFalse(called)
        assertNotNull(result)
        assertEquals(204, result!!.statusCode)
        assertEquals("*", result.headers["Access-Control-Allow-Origin"])
        assertEquals("no-store", result.headers["Cache-Control"])
        assertEquals("", result.body)
    }

    // =========================================================================
    // Group 2: Non-Intercept Passthrough Guards
    // =========================================================================

    @Test
    fun `non virtual urls, main frame requests, and non portal hosts return null`() {
        val fetcher = BridgeHttpFetcher { _, _ ->
            throw AssertionError("Bridge fetcher must not be called for passthrough URLs")
        }

        assertNull(TransparentHistoryAccelerator.routeVirtualRequest(null, "GET", false, true, fetcher))
        assertNull(
            TransparentHistoryAccelerator.routeVirtualRequest(
                "https://antigravity.google.com/__agy_local/api/ping",
                "GET",
                isForMainFrame = true,
                bridgeConnected = true,
                fetcher = fetcher
            )
        )
        assertNull(
            TransparentHistoryAccelerator.routeVirtualRequest(
                "https://evil.com/__agy_local/api/ping",
                "GET",
                isForMainFrame = false,
                bridgeConnected = true,
                fetcher = fetcher
            )
        )
        assertNull(
            TransparentHistoryAccelerator.routeVirtualRequest(
                "http://antigravity.google.com/__agy_local/api/ping",
                "GET",
                isForMainFrame = false,
                bridgeConnected = true,
                fetcher = fetcher
            )
        )
        assertNull(
            TransparentHistoryAccelerator.routeVirtualRequest(
                "https://user@antigravity.google.com/__agy_local/api/ping",
                "GET",
                isForMainFrame = false,
                bridgeConnected = true,
                fetcher = fetcher
            )
        )
        assertNull(
            TransparentHistoryAccelerator.routeVirtualRequest(
                "https://antigravity.google.com:8443/__agy_local/api/ping",
                "GET",
                isForMainFrame = false,
                bridgeConnected = true,
                fetcher = fetcher
            )
        )
        assertNull(
            TransparentHistoryAccelerator.routeVirtualRequest(
                "https://antigravity.google.com/u/2",
                "GET",
                isForMainFrame = false,
                bridgeConnected = true,
                fetcher = fetcher
            )
        )
        assertNull(
            TransparentHistoryAccelerator.routeVirtualRequest(
                "https://fonts.gstatic.com/s/roboto/v30/font.woff2",
                "GET",
                isForMainFrame = false,
                bridgeConnected = true,
                fetcher = fetcher
            )
        )
    }

    @Test
    fun `unsupported http methods return 405 without hitting bridge`() {
        var called = false
        for (method in listOf("POST", "PUT", "DELETE", "PATCH")) {
            val result = TransparentHistoryAccelerator.routeVirtualRequest(
                url = "https://antigravity.google.com/__agy_local/api/conversations",
                method = method,
                isForMainFrame = false,
                bridgeConnected = true
            ) { _, _ ->
                called = true
                HttpResult(ok = true, statusCode = 200, body = "{}")
            }
            assertFalse(called)
            assertNotNull(result)
            assertEquals(405, result!!.statusCode)
            assertTrue(result.body.contains(""""fallback":"cloud""""))
        }
    }

    // =========================================================================
    // Group 3: Path Safety & Traversal Rejection
    // =========================================================================

    @Test
    fun `path traversal, encoded dots, backslashes, and unknown paths return 404 without hitting bridge`() {
        val maliciousUrls = listOf(
            "https://antigravity.google.com/__agy_local/",
            "https://antigravity.google.com/__agy_local/../etc/passwd",
            "https://antigravity.google.com/__agy_local/api/%2e%2e/secret",
            "https://antigravity.google.com/__agy_local/api/conversation/..",
            "https://antigravity.google.com/__agy_local/api/conversation/a/b",
            "https://antigravity.google.com/__agy_local/api/admin",
            "https://antigravity.google.com/__agy_local/api/conversation/foo%00bar",
            "https://antigravity.google.com/__agy_local/api/conversation/foo\\bar"
        )
        for (badUrl in maliciousUrls) {
            assertNull("extractBridgeApiPath must reject $badUrl", TransparentHistoryAccelerator.extractBridgeApiPath(badUrl))
            if (TransparentHistoryAccelerator.isLocalVirtualUrl(badUrl)) {
                var called = false
                val res = TransparentHistoryAccelerator.routeVirtualRequest(
                    url = badUrl,
                    method = "GET",
                    isForMainFrame = false,
                    bridgeConnected = true
                ) { _, _ ->
                    called = true
                    HttpResult(ok = true, statusCode = 200, body = "{}")
                }
                assertFalse("Bridge must not be called for $badUrl", called)
                assertEquals(404, res!!.statusCode)
            }
        }
    }

    // =========================================================================
    // Group 4: Connected Bridge Local-First Response
    // =========================================================================

    @Test
    fun `connected bridge returns 200 json with cors and no-store headers`() {
        val payload = """{"ok":true,"source":"db+jsonl","items":[{"id":"abc-1","title":"Test"}]}"""
        val result = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/conversations?limit=50",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = true
        ) { _, _ ->
            HttpResult(ok = true, statusCode = 200, body = payload)
        }

        assertNotNull(result)
        assertEquals(200, result!!.statusCode)
        assertEquals("application/json", result.contentType)
        assertEquals("*", result.headers["Access-Control-Allow-Origin"])
        assertEquals("no-store", result.headers["Cache-Control"])
        assertEquals(payload, result.body)
    }

    @Test
    fun `isBridgeConnected matches local link kinds and rejects cloud or offline`() {
        assertTrue(TransparentHistoryAccelerator.isBridgeConnected(LinkSnapshot(LinkKind.WIRED, "127.0.0.1", 1L)))
        assertTrue(TransparentHistoryAccelerator.isBridgeConnected(LinkSnapshot(LinkKind.WIRELESS, "192.168.8.101", 2L)))
        assertTrue(TransparentHistoryAccelerator.isBridgeConnected(LinkSnapshot(LinkKind.REMOTE_LAN, "10.0.0.2", 8L)))
        assertFalse(TransparentHistoryAccelerator.isBridgeConnected(LinkSnapshot(LinkKind.CLOUD, "", null)))
        assertFalse(TransparentHistoryAccelerator.isBridgeConnected(LinkSnapshot(LinkKind.OFFLINE, "", null)))
    }

    // =========================================================================
    // Group 5: Disconnected / Error 503 Cloud Fallback
    // =========================================================================

    @Test
    fun `disconnected bridge immediately returns 503 cloud fallback without calling fetcher`() {
        var called = false
        val result = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/conversations",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = false
        ) { _, _ ->
            called = true
            HttpResult(ok = true, statusCode = 200, body = """{"ok":true}""")
        }

        assertFalse(called)
        assertEquals(503, result!!.statusCode)
        assertEquals(TransparentHistoryAccelerator.FALLBACK_CLOUD_BODY, result.body)
        assertTrue(result.body.contains(""""fallback":"cloud""""))
    }

    @Test
    fun `bridge exception or non-json body degrades cleanly to 503 cloud fallback`() {
        val throwingRes = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/ping",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = true
        ) { _, _ ->
            throw RuntimeException("simulated socket timeout")
        }
        assertEquals(503, throwingRes!!.statusCode)
        assertEquals(TransparentHistoryAccelerator.FALLBACK_CLOUD_BODY, throwingRes.body)

        val corruptRes = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/ping",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = true
        ) { _, _ ->
            HttpResult(ok = true, statusCode = 200, body = "<html>bad gateway</html>")
        }
        assertEquals(503, corruptRes!!.statusCode)
        assertEquals(TransparentHistoryAccelerator.FALLBACK_CLOUD_BODY, corruptRes.body)

        val gateway502 = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/ping",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = true
        ) { _, _ ->
            HttpResult(ok = false, statusCode = 502, body = "")
        }
        assertEquals(503, gateway502!!.statusCode)
    }

    // =========================================================================
    // Group 6: TrustedTypes & CSP Safety Audit on Injected JS
    // =========================================================================

    @Test
    fun `accelerator js complies with TrustedTypes CSP and includes live bridge flag`() {
        val jsConnected = TransparentHistoryAccelerator.buildAcceleratorJs(bridgeConnected = true)
        val jsCloud = TransparentHistoryAccelerator.buildAcceleratorJs(bridgeConnected = false)

        assertTrue(jsConnected.contains("__agyLocalBridgeConnected = true"))
        assertTrue(jsCloud.contains("__agyLocalBridgeConnected = false"))
        assertTrue(jsConnected.contains("__agy_local"))
        assertTrue(jsConnected.contains("window.fetch"))
        assertTrue(jsConnected.contains("antigravity.google.com"))
        assertTrue(jsConnected.contains("__agyLocalAccelInstalled"))
        assertTrue(jsConnected.contains("try {"))
        assertTrue(jsConnected.contains("catch"))

        val forbiddenPatterns = listOf(
            Regex("""\.innerHTML\s*="""),
            Regex("""\.outerHTML\s*="""),
            Regex("""document\.write\s*\("""),
            Regex("""document\.writeln\s*\("""),
            Regex("""insertAdjacentHTML"""),
            Regex("""<script[\s>]""", RegexOption.IGNORE_CASE),
            Regex("""\beval\s*\("""),
            Regex("""new\s+Function\s*\(""")
        )
        for (pattern in forbiddenPatterns) {
            assertFalse("Forbidden TrustedTypes/CSP sink matched: $pattern", pattern.containsMatchIn(jsConnected))
        }
    }

    // =========================================================================
    // Group 7: Account Lock & AccountSessionGuard Compatibility (R1 x R3)
    // =========================================================================

    @Test
    fun `account session guard preserves __agy_local routes without rewriting to u_N`() {
        val pingUrl = "https://antigravity.google.com/__agy_local/api/ping"
        val convUrl = "https://antigravity.google.com/__agy_local/api/conversations?limit=20"

        assertEquals(NavDecision.ALLOW, AccountSessionGuard.evaluateNavigation(convUrl, lockedIndex = 2, isRedirect = false))
        assertEquals(pingUrl, AccountSessionGuard.normalizePortalUrl(pingUrl, lockedIndex = 3))
        assertEquals(convUrl, AccountSessionGuard.normalizePortalUrl(convUrl, lockedIndex = 5))
    }

    // =========================================================================
    // Group 8: Concurrency & Response Isolation
    // =========================================================================

    @Test
    fun `parallel virtual route calls maintain response isolation`() {
        val pool = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(8)
        val errors = AtomicInteger(0)

        try {
            for (i in 0 until 8) {
                pool.execute {
                    try {
                        val cid = "conv-$i"
                        val res = TransparentHistoryAccelerator.routeVirtualRequest(
                            url = "https://antigravity.google.com/__agy_local/api/conversation/$cid",
                            method = "GET",
                            isForMainFrame = false,
                            bridgeConnected = true
                        ) { path, _ ->
                            HttpResult(ok = true, statusCode = 200, body = """{"ok":true,"path":"$path"}""")
                        }
                        if (res == null || res.statusCode != 200 || !res.body.contains(cid)) {
                            errors.incrementAndGet()
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertEquals(0, errors.get())
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // Group 9: WebSubresourceCache Pure-Kotlin & Proxy-Port Verification (F15)
    // =========================================================================

    @Test
    fun `subresource cache enforces dot boundary hosts and excludes js and wasm`() {
        assertTrue(WebSubresourceCache.isAllowedStaticHost("gstatic.com"))
        assertTrue(WebSubresourceCache.isAllowedStaticHost("fonts.gstatic.com"))
        assertTrue(WebSubresourceCache.isAllowedStaticHost("lh3.googleusercontent.com"))
        assertFalse(WebSubresourceCache.isAllowedStaticHost("evilgstatic.com"))
        assertFalse(WebSubresourceCache.isAllowedStaticHost("not-googleusercontent.com"))
        assertFalse(WebSubresourceCache.isAllowedStaticHost("antigravity.google.com"))

        assertNotNull(
            WebSubresourceCache.resolveStaticAssetSpec(
                "https://fonts.gstatic.com/s/inter/v1/font.woff2",
                "get",
                isForMainFrame = false
            )
        )
        assertNull(
            WebSubresourceCache.resolveStaticAssetSpec(
                "https://www.gstatic.com/og/_/js/app.js",
                "GET",
                isForMainFrame = false
            )
        )
        assertNull(
            WebSubresourceCache.resolveStaticAssetSpec(
                "https://www.gstatic.com/runtime/engine.wasm",
                "GET",
                isForMainFrame = false
            )
        )
        assertNull(
            WebSubresourceCache.resolveStaticAssetSpec(
                "https://evilgstatic.com/avatar.png",
                "GET",
                isForMainFrame = false
            )
        )
        assertNull(
            WebSubresourceCache.resolveStaticAssetSpec(
                "https://lh3.googleusercontent.com/avatar.png",
                "GET",
                isForMainFrame = true
            )
        )
    }

    @Test
    fun `subresource cache fetches via local loopback proxy, writes atomically, and serves cache hits`() {
        val cacheDir = File(tempFolder.root, "static_cache")
        val payload = ByteArray(128) { (it % 97).toByte() }
        val spec = WebSubresourceCache.resolveStaticAssetSpec(
            "http://fonts.gstatic.com/s/inter/v1/test.woff2",
            "GET",
            isForMainFrame = false
        )!!

        val server = ServerSocket(0)
        val proxyPort = server.localPort
        val requestCount = AtomicInteger(0)
        val serverThread = Thread {
            try {
                val sock = server.accept()
                sock.use { client ->
                    requestCount.incrementAndGet()
                    val reader = client.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = client.getOutputStream()
                    val hdr = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Length: ${payload.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                    out.write(hdr)
                    out.write(payload)
                    out.flush()
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }

        try {
            val missResult = WebSubresourceCache.serveOrFetchAsset(
                cacheDir = cacheDir,
                spec = spec,
                relayPort = proxyPort,
                isOffline = false,
                fetcher = WebSubresourceCache::fetchViaLoopbackProxy
            )
            assertNotNull(missResult)
            assertEquals("font/woff2", missResult!!.mimeType)
            assertEquals("cross-origin", missResult.headers["Cross-Origin-Resource-Policy"])
            assertArrayEquals(payload, missResult.streamProvider().use { it.readBytes() })
            assertEquals(1, requestCount.get())

            // Verify atomic commit left no stray .tmp files and hit serves from disk without hitting network
            val files = cacheDir.listFiles()?.toList().orEmpty()
            assertEquals(1, files.size)
            assertFalse(files[0].name.endsWith(".tmp"))

            val hitResult = WebSubresourceCache.serveOrFetchAsset(
                cacheDir = cacheDir,
                spec = spec,
                relayPort = 0,
                isOffline = false
            ) { _, _ ->
                throw AssertionError("Cache hit must not invoke network fetcher")
            }
            assertNotNull(hitResult)
            assertArrayEquals(payload, hitResult!!.streamProvider().use { it.readBytes() })
        } finally {
            try { server.close() } catch (_: Exception) {}
            serverThread.join(1000)
        }
    }

    @Test
    fun `subresource cache returns null gracefully on invalid relayPort, offline, or oversized body`() {
        val cacheDir = File(tempFolder.root, "empty_cache")
        val spec = WebSubresourceCache.resolveStaticAssetSpec(
            "https://lh3.googleusercontent.com/a/avatar.png",
            "GET",
            isForMainFrame = false
        )!!

        // relayPort <= 0 must return null without calling fetcher (no unproxied direct network)
        assertNull(
            WebSubresourceCache.serveOrFetchAsset(cacheDir, spec, relayPort = 0, isOffline = false) { _, _ ->
                throw AssertionError("Must not fetch when relayPort <= 0")
            }
        )
        // Offline must return null on cache miss
        assertNull(
            WebSubresourceCache.serveOrFetchAsset(cacheDir, spec, relayPort = 18080, isOffline = true) { _, _ ->
                throw AssertionError("Must not fetch when offline")
            }
        )
        // Non-200 or empty body must not be cached
        assertNull(
            WebSubresourceCache.serveOrFetchAsset(cacheDir, spec, relayPort = 18080, isOffline = false) { _, _ ->
                FetchedAssetBytes(404, "not found".toByteArray())
            }
        )
        assertNull(
            WebSubresourceCache.serveOrFetchAsset(cacheDir, spec, relayPort = 18080, isOffline = false) { _, _ ->
                FetchedAssetBytes(200, ByteArray(0))
            }
        )
        // Bounded read rejects payloads larger than MAX_ASSET_BYTES
        val oversized = ByteArray(WebSubresourceCache.MAX_ASSET_BYTES + 16)
        assertNull(WebSubresourceCache.readBoundedBytes(ByteArrayInputStream(oversized), WebSubresourceCache.MAX_ASSET_BYTES))
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)
    }

    // =========================================================================
    // Group 10: Regional aiplatform Host Matching & Empty-Local Fallback (M5-P1)
    // =========================================================================

    @Test
    fun `aiplatform host matcher and js regex accept regional hyphenated hosts and reject spoofs`() {
        val positiveHosts = listOf(
            "aiplatform.googleapis.com",
            "us-central1-aiplatform.googleapis.com",
            "europe-west4-aiplatform.googleapis.com",
            "us-central1.aiplatform.googleapis.com",
            "v1.us-central1-aiplatform.googleapis.com",
            "us-central1-aiplatform.sandbox.googleapis.com",
            "US-CENTRAL1-AIPLATFORM.GOOGLEAPIS.COM"
        )
        val negativeHosts = listOf(
            "",
            "   ",
            "-aiplatform.googleapis.com",
            ".aiplatform.googleapis.com",
            "notaiplatform.googleapis.com",
            "aiplatformevil.googleapis.com",
            "aiplatform-.googleapis.com",
            "aiplatform.googleapis.com.evil.com",
            "antigravity.google.com",
            "daily-cloudcode-pa.googleapis.com"
        )

        val js = TransparentHistoryAccelerator.buildAcceleratorJs(bridgeConnected = true)
        val regexMatch = Regex("""if\s*\(!\/([^/]+)\/i\.test\(apiHost\)\)""").find(js)
        assertNotNull("Expected aiplatform regex inside buildAcceleratorJs", regexMatch)
        val jsExtractedRegex = Regex(regexMatch!!.groupValues[1], RegexOption.IGNORE_CASE)

        assertFalse(TransparentHistoryAccelerator.isAiplatformHost(null))
        for (host in positiveHosts) {
            assertTrue("isAiplatformHost must accept $host", TransparentHistoryAccelerator.isAiplatformHost(host))
            assertTrue("JS regex must accept $host", jsExtractedRegex.matches(host))
        }
        for (host in negativeHosts) {
            assertFalse("isAiplatformHost must reject '$host'", TransparentHistoryAccelerator.isAiplatformHost(host))
            assertFalse("JS regex must reject '$host'", jsExtractedRegex.matches(host.trim()))
        }
    }

    @Test
    fun `empty local items or unmappable local items short-circuit to cloudPromise instead of returning empty tasks`() {
        val js = TransparentHistoryAccelerator.buildAcceleratorJs(bridgeConnected = true)

        // Check empty localJson.items short-circuit before 350ms Promise.race
        val emptyCheckPattern = Regex(
            """if\s*\(!localJson\s*\|\|\s*!localJson\.ok\s*\|\|\s*!Array\.isArray\(localJson\.items\)\s*\|\|\s*localJson\.items\.length\s*===\s*0\)\s*\{\s*return\s+cloudPromise;\s*\}"""
        )
        assertTrue(
            "Expected localJson.items.length === 0 short-circuit to cloudPromise",
            emptyCheckPattern.containsMatchIn(js)
        )

        val emptyCheckPos = emptyCheckPattern.find(js)!!.range.first
        val racePos = js.indexOf("Promise.race([")
        assertTrue("Short-circuit must appear before Promise.race", emptyCheckPos in 0 until racePos)

        // Check mapped.length === 0 guard before makeJsonResponse({ tasks: mapped })
        val mappedGuardPattern = Regex(
            """if\s*\(mapped\.length\s*===\s*0\)\s*\{\s*return\s*\(raceWinner\s*&&\s*raceWinner\s*!==\s*'__TIMEOUT__'\)\s*\?\s*raceWinner\s*:\s*cloudPromise;\s*\}"""
        )
        assertTrue(
            "Expected mapped.length === 0 guard to fall back to raceWinner or cloudPromise",
            mappedGuardPattern.containsMatchIn(js)
        )
    }

    // =========================================================================
    // Group 11: Tier 5 Adversarial Edge Cases (URL href, HEAD, 400/404, Cache Race & Corruption)
    // =========================================================================

    @Test
    fun `accelerator js extracts url from both Request url and URL href objects`() {
        val js = TransparentHistoryAccelerator.buildAcceleratorJs(bridgeConnected = true)
        assertTrue(js.contains("input.url ? String(input.url) : (input.href ? String(input.href) : '')"))
    }

    @Test
    fun `virtual router handles HEAD 200 empty body, JSON 400-404 passthrough, non-JSON 503, and encoded null query rejection`() {
        val headRes = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/ping",
            method = "HEAD",
            isForMainFrame = false,
            bridgeConnected = true
        ) { _, _ -> HttpResult(ok = true, statusCode = 200, body = """{"ok":true}""") }
        assertNotNull(headRes)
        assertEquals(200, headRes!!.statusCode)
        assertEquals("", headRes.body)

        for (code in listOf(400, 404)) {
            val jsonPass = TransparentHistoryAccelerator.routeVirtualRequest(
                url = "https://antigravity.google.com/__agy_local/api/conversation/c1",
                method = "GET",
                isForMainFrame = false,
                bridgeConnected = true
            ) { _, _ -> HttpResult(ok = false, statusCode = code, body = """{"ok":false,"error":"err_$code"}""") }
            assertNotNull(jsonPass)
            assertEquals(code, jsonPass!!.statusCode)
            assertTrue(jsonPass.body.contains("err_$code"))

            val nonJsonFallback = TransparentHistoryAccelerator.routeVirtualRequest(
                url = "https://antigravity.google.com/__agy_local/api/conversation/c1",
                method = "GET",
                isForMainFrame = false,
                bridgeConnected = true
            ) { _, _ -> HttpResult(ok = false, statusCode = code, body = "<html>Not JSON</html>") }
            assertNotNull(nonJsonFallback)
            assertEquals(503, nonJsonFallback!!.statusCode)
        }

        val nullQueryRes = TransparentHistoryAccelerator.routeVirtualRequest(
            url = "https://antigravity.google.com/__agy_local/api/conversations?q=abc%00def",
            method = "GET",
            isForMainFrame = false,
            bridgeConnected = true
        ) { _, _ -> throw AssertionError("Null query must be rejected 404") }
        assertNotNull(nullQueryRes)
        assertEquals(404, nullQueryRes!!.statusCode)
    }

    @Test
    fun `subresource cache recovers from 0-byte corrupt cache file, handles MAX_ASSET_BYTES boundary, and handles concurrent misses`() {
        val cacheDir = File(tempFolder.root, "tier5_cache").apply { mkdirs() }
        val spec = WebSubresourceCache.resolveStaticAssetSpec(
            "https://lh3.googleusercontent.com/a/avatar.png?sz=64",
            "GET",
            isForMainFrame = false
        )
        assertNotNull(spec)
        assertNull(
            WebSubresourceCache.resolveStaticAssetSpec(
                "https://user:pass@lh3.googleusercontent.com/a/avatar.png",
                "GET",
                isForMainFrame = false
            )
        )

        // 1. Pre-seed 0-byte corrupt cache file and verify recovery overwrites it cleanly
        val corruptFile = File(cacheDir, spec!!.cacheKey).apply { writeBytes(ByteArray(0)) }
        val freshBytes = ByteArray(256) { (it % 71).toByte() }
        val recovered = WebSubresourceCache.serveOrFetchAsset(
            cacheDir = cacheDir,
            spec = spec,
            relayPort = 18080,
            isOffline = false
        ) { _, _ -> FetchedAssetBytes(200, freshBytes) }
        assertNotNull(recovered)
        assertArrayEquals(freshBytes, recovered!!.streamProvider().use { it.readBytes() })
        assertEquals(freshBytes.size.toLong(), corruptFile.length())

        // 2. Exact MAX_ASSET_BYTES boundary succeeds; MAX_ASSET_BYTES + 1 fails
        val exactMax = ByteArray(WebSubresourceCache.MAX_ASSET_BYTES) { 7 }
        assertNotNull(WebSubresourceCache.readBoundedBytes(ByteArrayInputStream(exactMax), WebSubresourceCache.MAX_ASSET_BYTES))
        val overMax = ByteArray(WebSubresourceCache.MAX_ASSET_BYTES + 1) { 7 }
        assertNull(WebSubresourceCache.readBoundedBytes(ByteArrayInputStream(overMax), WebSubresourceCache.MAX_ASSET_BYTES))

        // 3. Concurrent cache misses on separate spec do not corrupt cache file
        val raceSpec = WebSubresourceCache.resolveStaticAssetSpec(
            "https://fonts.gstatic.com/s/inter/v1/race.woff2",
            "GET",
            isForMainFrame = false
        )!!
        val racePayload = ByteArray(512) { (it % 43).toByte() }
        val pool = Executors.newFixedThreadPool(6)
        val latch = CountDownLatch(6)
        val errors = AtomicInteger(0)
        try {
            for (i in 0 until 6) {
                pool.execute {
                    try {
                        val r = WebSubresourceCache.serveOrFetchAsset(cacheDir, raceSpec, relayPort = 18080, isOffline = false) { _, _ ->
                            FetchedAssetBytes(200, racePayload)
                        }
                        if (r == null || !r.streamProvider().use { it.readBytes() }.contentEquals(racePayload)) {
                            errors.incrementAndGet()
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertEquals(0, errors.get())
        } finally {
            pool.shutdownNow()
        }

        // 4. fetchViaLoopbackProxy rejects non-200 response
        ServerSocket(0).use { srv ->
            val t = Thread {
                srv.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    while (true) {
                        val l = r.readLine() ?: break
                        if (l.isEmpty()) break
                    }
                    s.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }
            assertNull(WebSubresourceCache.fetchViaLoopbackProxy("http://fonts.gstatic.com/s/missing.woff2", srv.localPort))
            t.join(1000)
        }
    }

    @Test
    fun `accelerator js supports live bridge query and cloud-to-lan recovery reload cleanly`() {
        val jsRecover = TransparentHistoryAccelerator.buildAcceleratorJs(
            bridgeConnected = true,
            localRelayPort = 41234,
            allowRecoverReload = true
        )
        assertTrue(jsRecover.contains("__agyLocalBridgeConnected = true"))
        assertTrue(jsRecover.contains("window.__agyLocalRelayPort = 41234"))
        assertTrue(jsRecover.contains("isBridgeConnected"))
        assertTrue(jsRecover.contains("getRelayPort"))
        assertTrue(jsRecover.contains("__agyTryRecoverStuckLoading"))
        assertTrue(jsRecover.contains("if (true && window.__agyLocalBridgeConnected"))
        assertFalse(jsRecover.contains(".innerHTML"))
    }

    @Test
    fun `accelerator js intercepts new ProxyCommand and StreamProxyCommand XHR RPCs safely`() {
        val js = TransparentHistoryAccelerator.buildAcceleratorJs(
            bridgeConnected = true,
            localRelayPort = 43210
        )
        assertTrue(js.contains("XMLHttpRequest.prototype"))
        assertTrue(js.contains("ProxyCommand"))
        assertTrue(js.contains("StreamProxyCommand"))
        assertTrue(js.contains("application/json+protobuf"))
        assertTrue(js.contains("normalizeBase64"))
        assertTrue(js.contains("extractHeaderFromPairs"))
        assertTrue(js.contains("window.__agyLocalRelayPort = 43210"))
        assertFalse(js.contains(".innerHTML"))
        assertFalse(Regex("""\beval\s*\(""").containsMatchIn(js))
    }
}
