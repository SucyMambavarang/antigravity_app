package com.example.antigravity

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Accelerates Cloud Mode (`antigravity.google.com`) conversation switching by caching immutable
 * static subresources (fonts, icons, avatars on `gstatic.com` / `googleusercontent.com`) on local
 * flash storage so they never contend with conversation RPC streams over overseas proxies.
 * Note: Never intercepts `.js`/`.wasm` or API requests so Chromium V8 CodeCache & HTTP/2 streaming stay native.
 */
object WebSubresourceCache {

    private const val CACHE_DIR_NAME = "immutable_static_cache"
    private const val MAX_ASSET_BYTES = 3 * 1024 * 1024

    private val STATIC_EXTENSIONS = setOf(
        ".woff2", ".woff", ".ttf", ".otf", ".png", ".webp", ".svg", ".ico"
    )

    fun maybeServeStaticAsset(context: Context, request: WebResourceRequest?): WebResourceResponse? {
        if (request == null || request.method != "GET" || request.isForMainFrame) return null
        val uri = request.url ?: return null
        val host = uri.host?.lowercase() ?: return null
        val path = uri.path?.lowercase() ?: return null

        val isGoogleStaticHost = host.endsWith("gstatic.com") || host.endsWith("googleusercontent.com")
        val matchedExt = STATIC_EXTENSIONS.firstOrNull { path.endsWith(it) }
        if (!isGoogleStaticHost || matchedExt == null) return null

        val mimeType = when (matchedExt) {
            ".woff2" -> "font/woff2"
            ".woff" -> "font/woff"
            ".ttf" -> "font/ttf"
            ".otf" -> "font/otf"
            ".png" -> "image/png"
            ".webp" -> "image/webp"
            ".svg" -> "image/svg+xml"
            ".ico" -> "image/x-icon"
            else -> return null
        }

        val urlString = uri.toString()
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val key = sha256Hex(urlString)
        val cachedFile = File(cacheDir, key)

        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "public, max-age=31536000, immutable"
        )

        if (cachedFile.isFile && cachedFile.length() > 0) {
            return try {
                WebResourceResponse(mimeType, null, 200, "OK", headers, cachedFile.inputStream())
            } catch (_: Exception) {
                null
            }
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 6000
                instanceFollowRedirects = true
            }
            if (conn.responseCode == 200) {
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.isNotEmpty() && bytes.size <= MAX_ASSET_BYTES) {
                    try {
                        cachedFile.writeBytes(bytes)
                    } catch (_: Exception) {}
                }
                WebResourceResponse(mimeType, null, 200, "OK", headers, ByteArrayInputStream(bytes))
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

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }
}
