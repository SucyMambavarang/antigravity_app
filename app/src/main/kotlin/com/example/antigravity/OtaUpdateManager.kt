package com.example.antigravity

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Built-in Automatic OTA Self-Update Engine:
 * 1. Automatically detects newer APK builds pushed on the PC Local Bridge (`/api/update` -> `/api/apk`
 *    at 30 MB/s LAN/USB speed, <0.4s download!)
 * 2. Falls back to GitHub Releases (`SucyMambavarang/antigravity_app/releases/latest`) when away from PC
 * 3. Triggers seamless in-place `ACTION_VIEW` upgrade (preserving 100% WebView cookies & login state)
 */
object OtaUpdateManager {

    private const val GITHUB_LATEST_API =
        "https://api.github.com/repos/SucyMambavarang/antigravity_app/releases/latest"
    private const val OTA_DIR = "ota_apk"
    private const val PREFS_NAME = "antigravity_prefs"
    private const val KEY_PROMPTED_VER = "last_ota_prompted_version_code"
    private const val KEY_GITHUB_PROMPTED_TAG = "last_ota_github_prompted_tag"
    private const val MIN_VALID_APK_BYTES = 100_000L

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val checkingOrDownloading = AtomicBoolean(false)

    @Volatile
    private var pendingApkFileToInstall: File? = null

    private fun postToastIfAlive(activity: Activity, message: String, duration: Int) {
        mainHandler.post {
            if (!activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, message, duration).show()
            }
        }
    }

    fun getInstalledVersionCode(context: Context): Long {
        return try {
            val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode.toLong()
            }
        } catch (_: Exception) {
            0L
        }
    }

    fun getInstalledVersionName(context: Context): String {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    /**
     * Resumes pending APK installation if the user just returned from granting "Install unknown apps".
     */
    fun onActivityResumeCheckPendingInstall(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val pending = pendingApkFileToInstall ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            activity.packageManager.canRequestPackageInstalls() &&
            pending.isFile
        ) {
            pendingApkFileToInstall = null
            launchSystemPackageInstaller(activity, pending)
        }
    }

    /**
     * Checks PC Local Bridge first (instant 0.3s LAN/USB OTA), then GitHub Releases if requested or remote.
     */
    fun checkForUpdateAsync(
        activity: Activity,
        manualTrigger: Boolean = false,
        checkGithubFallback: Boolean = false
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!checkingOrDownloading.compareAndSet(false, true)) return
        val appCtx = activity.applicationContext
        val installedCode = getInstalledVersionCode(appCtx)
        val installedName = getInstalledVersionName(appCtx)

        val submitted = try {
            ioExecutor.execute {
                var updateDownloadFailed = false
                try {
                    // 1. Check active PC Local Bridge (`127.0.0.1:8765` or Wi-Fi/Remote LAN IP)
                    val snap = LocalChannelMultiplexer.currentSnapshot
                    val bridgeHost = when (snap.kind) {
                        LinkKind.WIRED -> "127.0.0.1"
                        LinkKind.WIRELESS, LinkKind.REMOTE_LAN -> snap.bridgeHost
                        else -> null
                    }
                    val bridgePort = snap.bridgePort.takeIf { it in 1..65535 }
                        ?: LocalDiscoveryManager.DEFAULT_BRIDGE_PORT

                    if (!bridgeHost.isNullOrBlank()) {
                        val wifiNet = if (shouldBindWifiForOtaHost(bridgeHost)) {
                            LocalChannelMultiplexer.findPhysicalWifiNetwork(appCtx)
                        } else {
                            null
                        }
                        var effectiveNet = wifiNet
                        var bridgeUpdate = queryLocalBridgeUpdate(wifiNet, bridgeHost, bridgePort)
                        if (bridgeUpdate == null && wifiNet != null) {
                            effectiveNet = null
                            bridgeUpdate = queryLocalBridgeUpdate(null, bridgeHost, bridgePort)
                        }
                        if (bridgeUpdate != null) {
                            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            val lastPrompted = prefs.getLong(KEY_PROMPTED_VER, 0L)
                            if (shouldPromptBridgeUpdate(bridgeUpdate.versionCode, installedCode, lastPrompted, manualTrigger)) {
                                var apkFile = downloadApkToCache(
                                    appCtx,
                                    bridgeUpdate.downloadUrl,
                                    bridgeUpdate.versionName,
                                    effectiveNet,
                                    bypassProxy = true,
                                    expectedSizeBytes = bridgeUpdate.expectedSizeBytes,
                                    expectedSha256 = bridgeUpdate.expectedSha256
                                )
                                if (apkFile == null && effectiveNet != null) {
                                    apkFile = downloadApkToCache(
                                        appCtx,
                                        bridgeUpdate.downloadUrl,
                                        bridgeUpdate.versionName,
                                        network = null,
                                        bypassProxy = true,
                                        expectedSizeBytes = bridgeUpdate.expectedSizeBytes,
                                        expectedSha256 = bridgeUpdate.expectedSha256
                                    )
                                }
                                if (apkFile != null) {
                                    prefs.edit().putLong(KEY_PROMPTED_VER, bridgeUpdate.versionCode).apply()
                                    mainHandler.post {
                                        if (!activity.isFinishing && !activity.isDestroyed) {
                                            Toast.makeText(
                                                activity,
                                                "🚀 已从电脑极速拉取新版本 v${bridgeUpdate.versionName}，正在覆盖升级（保留登录态）",
                                                Toast.LENGTH_LONG
                                            ).show()
                                            promptOrInstallApk(activity, apkFile)
                                        }
                                    }
                                    return@execute
                                } else {
                                    updateDownloadFailed = true
                                }
                            }
                        }
                    }

                    // 2. Fallback: Check GitHub Releases Latest
                    if (manualTrigger || checkGithubFallback) {
                        val ghUpdate = queryGithubLatestRelease(installedName)
                        if (ghUpdate != null) {
                            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            val lastGithubTag = prefs.getString(KEY_GITHUB_PROMPTED_TAG, null)
                            if (shouldPromptGithubRelease(installedName, ghUpdate.versionName, lastGithubTag, manualTrigger)) {
                                postToastIfAlive(
                                    activity,
                                    "⬇️ 发现云端新版本 ${ghUpdate.versionName}，正在后台下载更新...",
                                    Toast.LENGTH_SHORT
                                )
                                val apkFile = downloadApkToCache(
                                    appCtx,
                                    ghUpdate.downloadUrl,
                                    ghUpdate.versionName,
                                    network = null,
                                    bypassProxy = false,
                                    expectedSizeBytes = ghUpdate.expectedSizeBytes,
                                    expectedSha256 = ghUpdate.expectedSha256
                                )
                                if (apkFile != null) {
                                    prefs.edit().putString(KEY_GITHUB_PROMPTED_TAG, ghUpdate.versionName).apply()
                                    mainHandler.post {
                                        if (!activity.isFinishing && !activity.isDestroyed) {
                                            promptOrInstallApk(activity, apkFile)
                                        }
                                    }
                                    return@execute
                                } else {
                                    updateDownloadFailed = true
                                }
                            }
                        } else if (manualTrigger) {
                            postToastIfAlive(
                                activity,
                                selectManualNoGithubMessage(updateDownloadFailed, installedName),
                                Toast.LENGTH_SHORT
                            )
                            return@execute
                        }
                    }

                    if (manualTrigger && updateDownloadFailed) {
                        postToastIfAlive(activity, "检查/下载更新失败，请稍后重试", Toast.LENGTH_SHORT)
                    }
                } catch (_: Exception) {
                    if (manualTrigger) {
                        postToastIfAlive(activity, "检查更新失败，请稍后重试", Toast.LENGTH_SHORT)
                    }
                } finally {
                    checkingOrDownloading.set(false)
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        } catch (_: Exception) {
            false
        }
        if (!submitted) {
            checkingOrDownloading.set(false)
        }
    }

    internal fun shouldBindWifiForOtaHost(host: String?): Boolean {
        return LocalDiscoveryManager.isPrivateOrCgnatIpv4(host)
    }

    internal fun selectManualNoGithubMessage(updateDownloadFailed: Boolean, installedName: String): String {
        return if (updateDownloadFailed) {
            "检查/下载更新失败，请稍后重试"
        } else {
            "✅ 当前已是最新版本 (v$installedName)"
        }
    }

    internal fun shouldPromptBridgeUpdate(
        remoteCode: Long,
        installedCode: Long,
        lastPromptedCode: Long,
        manualTrigger: Boolean
    ): Boolean {
        if (remoteCode <= installedCode) return false
        return manualTrigger || remoteCode > lastPromptedCode
    }

    internal fun shouldPromptGithubRelease(
        installedName: String,
        remoteTag: String,
        lastPromptedTag: String?,
        manualTrigger: Boolean
    ): Boolean {
        val cleanRemote = remoteTag.trim().removePrefix("v").removePrefix("V")
        if (cleanRemote.isBlank() || !isSemanticVersionNewer(cleanRemote, installedName)) return false
        if (manualTrigger) return true
        val cleanLast = lastPromptedTag?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        if (cleanLast.isEmpty()) return true
        return isSemanticVersionNewer(cleanRemote, cleanLast)
    }

    internal data class RemoteUpdateInfo(
        val versionCode: Long,
        val versionName: String,
        val downloadUrl: String,
        val expectedSizeBytes: Long = 0L,
        val expectedSha256: String = ""
    )

    internal fun parseLocalBridgeUpdateJson(rawJson: String, host: String, port: Int): RemoteUpdateInfo? {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return null
        val latestIdx = trimmed.indexOf("\"latestApk\"")
        val section = if (latestIdx >= 0) trimmed.substring(latestIdx) else trimmed
        val availableMatch = Regex(""""available"\s*:\s*(true|false)""").find(section) ?: return null
        if (availableMatch.groupValues[1] != "true") return null
        val code = Regex(""""versionCode"\s*:\s*(\d+)""").find(section)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: return null
        if (code <= 0L) return null
        val name = Regex(""""versionName"\s*:\s*"([^"]*)"""").find(section)?.groupValues?.getOrNull(1) ?: ""
        val sizeBytes = Regex(""""sizeBytes"\s*:\s*(\d+)""").find(section)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val sha256 = Regex(""""sha256"\s*:\s*"([A-Fa-f0-9]{64})"""").find(section)?.groupValues?.getOrNull(1) ?: ""
        return RemoteUpdateInfo(
            versionCode = code,
            versionName = name,
            downloadUrl = "http://$host:$port/api/apk",
            expectedSizeBytes = sizeBytes,
            expectedSha256 = sha256
        )
    }

    private fun queryLocalBridgeUpdate(network: Network?, host: String, port: Int): RemoteUpdateInfo? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$host:$port/api/update")
            conn = ((network?.openConnection(url, Proxy.NO_PROXY)
                ?: url.openConnection(Proxy.NO_PROXY)) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1200
                readTimeout = 1500
                useCaches = false
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                parseLocalBridgeUpdateJson(body, host, port)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {}
        }
    }

    private fun queryGithubLatestRelease(installedVersionName: String): RemoteUpdateInfo? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(GITHUB_LATEST_API)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tagName = json.optString("tag_name", "").removePrefix("v")
            if (tagName.isBlank() || !isSemanticVersionNewer(tagName, installedVersionName)) {
                return null
            }
            val assets = json.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val dlUrl = asset.optString("browser_download_url", "")
                if (dlUrl.endsWith(".apk", ignoreCase = true)) {
                    val syntheticCode = semanticToSyntheticCode(tagName)
                    val assetSize = asset.optLong("size", 0L).coerceAtLeast(0L)
                    return RemoteUpdateInfo(syntheticCode, tagName, dlUrl, expectedSizeBytes = assetSize)
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {}
        }
    }

    internal fun isSemanticVersionNewer(remoteVer: String, localVer: String): Boolean {
        val (rCore, rPre) = splitSemVer(remoteVer)
        val (lCore, lPre) = splitSemVer(localVer)
        val len = maxOf(rCore.size, lCore.size)
        for (i in 0 until len) {
            val rv = rCore.getOrElse(i) { 0 }
            val lv = lCore.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        // Core versions equal: release (null/empty pre-release) > pre-release
        if (rPre == lPre) return false
        if (rPre.isEmpty()) return true
        if (lPre.isEmpty()) return false
        return comparePreRelease(rPre, lPre) > 0
    }

    private fun splitSemVer(ver: String): Pair<List<Int>, String> {
        val clean = ver.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val dashIdx = clean.indexOf('-')
        val corePart = if (dashIdx >= 0) clean.substring(0, dashIdx) else clean
        val prePart = if (dashIdx >= 0) clean.substring(dashIdx + 1) else ""
        val coreNums = corePart.split(".").map { seg ->
            val digits = seg.takeWhile { it.isDigit() }
            digits.toIntOrNull() ?: 0
        }
        return coreNums to prePart
    }

    private fun comparePreRelease(a: String, b: String): Int {
        val aParts = a.split(".")
        val bParts = b.split(".")
        val len = maxOf(aParts.size, bParts.size)
        for (i in 0 until len) {
            if (i >= aParts.size) return -1
            if (i >= bParts.size) return 1
            val ap = aParts[i]
            val bp = bParts[i]
            val an = ap.toIntOrNull()
            val bn = bp.toIntOrNull()
            val cmp = when {
                an != null && bn != null -> an.compareTo(bn)
                an != null -> -1
                bn != null -> 1
                else -> ap.compareTo(bp)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    internal fun semanticToSyntheticCode(ver: String): Long {
        val (parts, _) = splitSemVer(ver)
        val major = parts.getOrElse(0) { 0 }.toLong()
        val minor = parts.getOrElse(1) { 0 }.toLong()
        val patch = parts.getOrElse(2) { 0 }.toLong()
        return major * 10_000L + minor * 100L + patch
    }

    private fun downloadApkToCache(
        context: Context,
        downloadUrl: String,
        versionName: String,
        network: Network?,
        bypassProxy: Boolean,
        expectedSizeBytes: Long = 0L,
        expectedSha256: String = ""
    ): File? {
        return downloadApkToCacheDir(
            cacheDir = context.cacheDir,
            downloadUrl = downloadUrl,
            versionName = versionName,
            network = network,
            bypassProxy = bypassProxy,
            expectedSizeBytes = expectedSizeBytes,
            expectedSha256 = expectedSha256
        )
    }

    internal fun downloadApkToCacheDir(
        cacheDir: File,
        downloadUrl: String,
        versionName: String,
        network: Network?,
        bypassProxy: Boolean,
        expectedSizeBytes: Long = 0L,
        expectedSha256: String = "",
        minValidBytes: Long = MIN_VALID_APK_BYTES
    ): File? {
        var conn: HttpURLConnection? = null
        var tempFile: File? = null
        return try {
            val outDir = File(cacheDir, OTA_DIR).apply { mkdirs() }
            outDir.listFiles()?.forEach { it.delete() }
            val safeVer = versionName.replace(Regex("""[^\w.-]"""), "_").ifBlank { "latest" }
            tempFile = File(outDir, "Antigravity-v${safeVer}.apk.part")
            val finalFile = File(outDir, "Antigravity-v${safeVer}.apk")

            val url = URL(downloadUrl)
            conn = (when {
                network != null -> network.openConnection(url, Proxy.NO_PROXY)
                bypassProxy -> url.openConnection(Proxy.NO_PROXY)
                else -> url.openConnection()
            } as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 25000
                instanceFollowRedirects = true
            }

            if (conn.responseCode != 200) {
                tempFile.delete()
                return null
            }
            conn.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                    output.flush()
                }
            }

            if (tempFile.length() < minValidBytes || !verifyApkIntegrity(tempFile, expectedSizeBytes, expectedSha256)) {
                tempFile.delete()
                return null
            }
            if (finalFile.exists()) {
                finalFile.delete()
            }
            if (!tempFile.renameTo(finalFile)) {
                tempFile.delete()
                return null
            }
            finalFile
        } catch (_: Exception) {
            try {
                tempFile?.delete()
            } catch (_: Exception) {}
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {}
        }
    }

    internal fun verifyApkIntegrity(file: File, expectedSizeBytes: Long, expectedSha256: String): Boolean {
        if (!file.isFile) return false
        if (expectedSizeBytes > 0L && file.length() != expectedSizeBytes) {
            return false
        }
        val cleanSha = expectedSha256.trim()
        if (cleanSha.isNotEmpty()) {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualHex.equals(cleanSha, ignoreCase = true)) {
                return false
            }
        }
        return true
    }

    private fun promptOrInstallApk(activity: Activity, apkFile: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingApkFileToInstall = apkFile
            Toast.makeText(
                activity,
                "请允许「安装未知应用」权限以启用自动推送升级",
                Toast.LENGTH_LONG
            ).show()
            try {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(permIntent)
            } catch (_: Exception) {}
            return
        }
        launchSystemPackageInstaller(activity, apkFile)
    }

    private fun launchSystemPackageInstaller(activity: Activity, apkFile: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            val apkUri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (_: Exception) {}
    }
}
