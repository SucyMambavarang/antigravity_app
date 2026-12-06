package com.example.antigravity

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

internal data class StaticAssetSpec(
    val urlString: String,
    val mimeType: String,
    val cacheKey: String
)

internal data class CachedAssetResult(
    val mimeType: String,
    val headers: Map<String, String>,
    val streamProvider: () -> InputStream
)

internal data class FetchedAssetBytes(
    val statusCode: Int,
    val bytes: ByteArray
)

/**
 * Accelerates Cloud Mode (`antigravity.google.com`) conversation switching by caching immutable
 * static subresources (fonts, icons, avatars on `gstatic.com` / `googleusercontent.com`) on local
 * flash storage so they never contend with conversation RPC streams over overseas proxies.
 *
 * Security & transport invariants:
 * - Never intercepts `.js`/`.wasm` or API requests so Chromium V8 CodeCache & HTTP/2 streaming stay native.
 * - Strict dot-boundary domain matching (`gstatic.com` / `googleusercontent.com`).
 * - All network cache-miss fetches route exclusively through `LocalChannelMultiplexer`'s loopback
 *   proxy (`127.0.0.1:localRelayPort`) so VPN TUN bypass & PC bridge continuity are respected.
 * - Atomic `.tmp` + `renameTo` writes prevent concurrent Chromium IO threads from serving partial files.
 */
object WebSubresourceCache {

    private const val CACHE_DIR_NAME = "immutable_static_cache"
    internal const val MAX_ASSET_BYTES = 3 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 2500
    private const val READ_TIMEOUT_MS = 4000

    private val STATIC_EXTENSIONS = setOf(
        ".woff2", ".woff", ".ttf", ".otf", ".png", ".webp", ".svg", ".ico"
    )

    private val STATIC_RESPONSE_HEADERS = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Cross-Origin-Resource-Policy" to "cross-origin",
        "Cache-Control" to "public, max-age=31536000, immutable"
    )

    internal fun isAllowedStaticHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(Locale.US) ?: return false
        if (normalized.isEmpty()) return false
        return normalized == "gstatic.com" ||
            normalized.endsWith(".gstatic.com") ||
            normalized == "googleusercontent.com" ||
            normalized.endsWith(".googleusercontent.com")
    }

    internal fun resolveStaticAssetSpec(
        urlString: String?,
        method: String?,
        isForMainFrame: Boolean
    ): StaticAssetSpec? {
        if (urlString.isNullOrBlank() || isForMainFrame) return null
        if (!method.equals("GET", ignoreCase = true)) return null

        val uri = try {
            URI(urlString.trim())
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!uri.userInfo.isNullOrEmpty()) return null

        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (!isAllowedStaticHost(host)) return null

        val path = uri.path?.lowercase(Locale.US) ?: return null
        val matchedExt = STATIC_EXTENSIONS.firstOrNull { path.endsWith(it) } ?: return null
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

        val canonicalUrl = urlString.trim()
        return StaticAssetSpec(
            urlString = canonicalUrl,
            mimeType = mimeType,
            cacheKey = sha256Hex(canonicalUrl)
        )
    }

    internal fun serveOrFetchAsset(
        cacheDir: File,
        spec: StaticAssetSpec,
        relayPort: Int,
        isOffline: Boolean,
        fetcher: (urlString: String, relayPort: Int) -> FetchedAssetBytes?
    ): CachedAssetResult? {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        val cachedFile = File(cacheDir, spec.cacheKey)
        if (cachedFile.isFile && cachedFile.length() > 0L) {
            return CachedAssetResult(
                mimeType = spec.mimeType,
                headers = STATIC_RESPONSE_HEADERS,
                streamProvider = { cachedFile.inputStream() }
            )
        }

        if (isOffline || relayPort <= 0) {
            return null
        }

        val fetched = try {
            fetcher(spec.urlString, relayPort)
        } catch (_: Exception) {
            null
        } ?: return null

        if (fetched.statusCode != 200 || fetched.bytes.isEmpty() || fetched.bytes.size > MAX_ASSET_BYTES) {
            return null
        }

        val tmpFile = File(
            cacheDir,
            "${spec.cacheKey}.${Thread.currentThread().id}.${System.nanoTime()}.tmp"
        )
        try {
            tmpFile.writeBytes(fetched.bytes)
            if (cachedFile.exists() && cachedFile.length() == 0L) {
                cachedFile.delete()
            }
            if (!tmpFile.renameTo(cachedFile)) {
                tmpFile.delete()
            }
        } catch (_: Exception) {
            try {
                tmpFile.delete()
            } catch (_: Exception) {}
        }

        return CachedAssetResult(
            mimeType = spec.mimeType,
            headers = STATIC_RESPONSE_HEADERS,
            streamProvider = { ByteArrayInputStream(fetched.bytes) }
        )
    }

    internal fun fetchViaLoopbackProxy(urlString: String, relayPort: Int): FetchedAssetBytes? {
        if (relayPort <= 0) return null
        var conn: HttpURLConnection? = null
        return try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", relayPort))
            conn = (URL(urlString).openConnection(proxy) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
            }
            if (conn.responseCode == 200) {
                val bytes = conn.inputStream.use { readBoundedBytes(it, MAX_ASSET_BYTES) } ?: return null
                if (bytes.isEmpty()) return null
                FetchedAssetBytes(statusCode = 200, bytes = bytes)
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

    internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    fun maybeServeStaticAsset(context: Context, request: WebResourceRequest?): WebResourceResponse? {
        if (request == null) return null
        val spec = resolveStaticAssetSpec(
            urlString = request.url?.toString(),
            method = request.method,
            isForMainFrame = request.isForMainFrame
        ) ?: return null

        val relayPort = LocalChannelMultiplexer.localRelayPort
        val isOffline = LocalChannelMultiplexer.currentSnapshot.kind == LinkKind.OFFLINE
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME)

        val served = serveOrFetchAsset(
            cacheDir = cacheDir,
            spec = spec,
            relayPort = relayPort,
            isOffline = isOffline,
            fetcher = ::fetchViaLoopbackProxy
        ) ?: return null

        return try {
            WebResourceResponse(
                served.mimeType,
                null,
                200,
                "OK",
                served.headers,
                served.streamProvider()
            )
        } catch (_: Exception) {
            null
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
