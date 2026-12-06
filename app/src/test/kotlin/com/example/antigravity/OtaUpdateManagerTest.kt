package com.example.antigravity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OtaUpdateManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `T5-OTA-01 bridge update prompt gating skips same or older code and does not advance on failure`() {
        assertFalse(OtaUpdateManager.shouldPromptBridgeUpdate(remoteCode = 9L, installedCode = 9L, lastPromptedCode = 0L, manualTrigger = false))
        assertFalse(OtaUpdateManager.shouldPromptBridgeUpdate(remoteCode = 8L, installedCode = 9L, lastPromptedCode = 0L, manualTrigger = false))
        assertTrue(OtaUpdateManager.shouldPromptBridgeUpdate(remoteCode = 10L, installedCode = 9L, lastPromptedCode = 0L, manualTrigger = false))
        // If download previously failed, lastPromptedCode remains 0 -> next auto check still retries
        assertTrue(OtaUpdateManager.shouldPromptBridgeUpdate(remoteCode = 10L, installedCode = 9L, lastPromptedCode = 0L, manualTrigger = false))
        // Once download succeeded and persisted 10L, auto check suppresses duplicate prompt while manualTrigger overrides
        assertFalse(OtaUpdateManager.shouldPromptBridgeUpdate(remoteCode = 10L, installedCode = 9L, lastPromptedCode = 10L, manualTrigger = false))
        assertTrue(OtaUpdateManager.shouldPromptBridgeUpdate(remoteCode = 10L, installedCode = 9L, lastPromptedCode = 10L, manualTrigger = true))
    }

    @Test
    fun `T5-OTA-02 github semantic tag tracking does not collide with local bridge versionCode`() {
        // GitHub synthetic code for 2.0.0 is 20000, while local bridge versionCode is e.g. 10
        assertEquals(20000L, OtaUpdateManager.semanticToSyntheticCode("2.0.0"))
        // Separate GitHub tag gating allows local bridge v10 to still trigger independently
        assertTrue(OtaUpdateManager.shouldPromptGithubRelease("1.9.0", "2.0.0", lastPromptedTag = null, manualTrigger = false))
        assertFalse(OtaUpdateManager.shouldPromptGithubRelease("1.9.0", "2.0.0", lastPromptedTag = "2.0.0", manualTrigger = false))
        assertTrue(OtaUpdateManager.shouldPromptBridgeUpdate(remoteCode = 10L, installedCode = 9L, lastPromptedCode = 9L, manualTrigger = false))
    }

    @Test
    fun `T5-OTA-03 downloadApkToCacheDir rejects truncated or sha256 mismatched payloads and deletes part files`() {
        val payload = ByteArray(110_000) { (it % 127).toByte() }
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        val jsonMeta = """
            {
              "ok": true,
              "latestApk": {
                "available": true,
                "versionCode": 10,
                "versionName": "2.0.0",
                "sizeBytes": ${payload.size},
                "sha256": "$expectedSha"
              }
            }
        """.trimIndent()
        val parsed = OtaUpdateManager.parseLocalBridgeUpdateJson(jsonMeta, "127.0.0.1", 8765)
        assertNotNull(parsed)
        assertEquals(10L, parsed!!.versionCode)
        assertEquals("2.0.0", parsed.versionName)
        assertEquals(payload.size.toLong(), parsed.expectedSizeBytes)
        assertEquals(expectedSha, parsed.expectedSha256)

        // 1. Truncated payload (< 100KB) is rejected and .part is deleted
        val cacheDir1 = File(tempFolder.root, "ota_trunc")
        ServerSocket(0).use { srv ->
            val port = srv.localPort
            val served = CountDownLatch(1)
            val t = Thread {
                srv.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val small = ByteArray(1024) { 1 }
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${small.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    s.getOutputStream().write(small)
                    s.getOutputStream().flush()
                    served.countDown()
                }
            }.apply { isDaemon = true; start() }

            val result = OtaUpdateManager.downloadApkToCacheDir(
                cacheDir = cacheDir1,
                downloadUrl = "http://127.0.0.1:$port/api/apk",
                versionName = "2.0.0",
                network = null,
                bypassProxy = true,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha
            )
            assertTrue(served.await(2, TimeUnit.SECONDS))
            t.join(1000)
            assertNull(result)
            val leftovers = File(cacheDir1, "ota_apk").listFiles()?.toList().orEmpty()
            assertEquals("Expected .part file cleaned up, got $leftovers", 0, leftovers.size)
        }

        // 2. Full >=100KB payload with wrong SHA-256 is rejected and .part is deleted
        val cacheDir2 = File(tempFolder.root, "ota_bad_sha")
        ServerSocket(0).use { srv ->
            val port = srv.localPort
            val t = Thread {
                srv.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    s.getOutputStream().write(payload)
                    s.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }

            val badShaResult = OtaUpdateManager.downloadApkToCacheDir(
                cacheDir = cacheDir2,
                downloadUrl = "http://127.0.0.1:$port/api/apk",
                versionName = "2.0.0",
                network = null,
                bypassProxy = true,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = "0".repeat(64)
            )
            t.join(2000)
            assertNull(badShaResult)
            assertEquals(0, File(cacheDir2, "ota_apk").listFiles()?.size ?: 0)
        }

        // 3. Valid payload matching sizeBytes and sha256 succeeds and renames to .apk
        val cacheDir3 = File(tempFolder.root, "ota_ok")
        ServerSocket(0).use { srv ->
            val port = srv.localPort
            val t = Thread {
                srv.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    s.getOutputStream().write(payload)
                    s.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }

            val okFile = OtaUpdateManager.downloadApkToCacheDir(
                cacheDir = cacheDir3,
                downloadUrl = "http://127.0.0.1:$port/api/apk",
                versionName = "2.0.0",
                network = null,
                bypassProxy = true,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha
            )
            t.join(2000)
            assertNotNull(okFile)
            assertTrue(okFile!!.isFile)
            assertEquals("Antigravity-v2.0.0.apk", okFile.name)
            assertEquals(payload.size.toLong(), okFile.length())
        }
    }

    @Test
    fun `T5-OTA-04 isSemanticVersionNewer handles pre-release suffixes and unequal segment counts`() {
        assertTrue(OtaUpdateManager.isSemanticVersionNewer("2.0.1-rc1", "2.0.0"))
        assertTrue(OtaUpdateManager.isSemanticVersionNewer("2.0.0", "2.0.0-rc1"))
        assertFalse(OtaUpdateManager.isSemanticVersionNewer("2.0.0-rc1", "2.0.0"))
        assertTrue(OtaUpdateManager.isSemanticVersionNewer("2.1", "2.0.9"))
        assertFalse(OtaUpdateManager.isSemanticVersionNewer("2.0.0", "2.0.0"))
        assertFalse(OtaUpdateManager.isSemanticVersionNewer("1.9.9", "2.0.0"))
    }

    @Test
    fun `T5-OTA-05 verifyApkIntegrity validates exact size and case-insensitive sha256`() {
        val sample = File(tempFolder.root, "sample.apk").apply {
            writeBytes(ByteArray(2048) { (it % 53).toByte() })
        }
        val shaUpper = MessageDigest.getInstance("SHA-256")
            .digest(sample.readBytes())
            .joinToString("") { "%02X".format(it) }

        assertTrue(OtaUpdateManager.verifyApkIntegrity(sample, 2048L, shaUpper))
        assertFalse(OtaUpdateManager.verifyApkIntegrity(sample, 2049L, shaUpper))
        assertFalse(OtaUpdateManager.verifyApkIntegrity(sample, 2048L, "f".repeat(64)))

        val failedMsg = OtaUpdateManager.selectManualNoGithubMessage(updateDownloadFailed = true, installedName = "1.9.0")
        assertFalse("Failed bridge download must not claim already latest", failedMsg.contains("最新版本"))
        assertTrue(failedMsg.contains("失败"))

        val latestMsg = OtaUpdateManager.selectManualNoGithubMessage(updateDownloadFailed = false, installedName = "1.9.0")
        assertTrue(latestMsg.contains("最新版本"))
    }
}
