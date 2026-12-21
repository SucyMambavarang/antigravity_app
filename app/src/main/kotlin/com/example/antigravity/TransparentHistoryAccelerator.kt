package com.example.antigravity

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal data class LocalRouteResult(
    val statusCode: Int,
    val reasonPhrase: String,
    val contentType: String,
    val headers: Map<String, String>,
    val body: String
)

internal fun interface BridgeHttpFetcher {
    fun get(path: String, timeoutMs: Int): HttpResult
}

/**
 * F15 & F16: Same-origin virtual bridge interceptor (`https://antigravity.google.com/__agy_local/...`)
 * paired with a TrustedTypes-compliant in-WebView fetch accelerator.
 *
 * When connected to the PC bridge (`WIRED`, `WIRELESS`, `REMOTE_LAN`), conversation list and
 * trajectory requests are accelerated/supplemented locally via `LocalChannelMultiplexer`.
 * When disconnected (`CLOUD`, `OFFLINE`) or on error/503, all requests fall back silently to cloud.
 */
object TransparentHistoryAccelerator {

    const val LOCAL_VIRTUAL_PREFIX = "/__agy_local/"
    const val FALLBACK_CLOUD_BODY = """{"ok":false,"fallback":"cloud"}"""
    private const val PORTAL_HOST = AccountSessionGuard.PORTAL_HOST
    private const val BRIDGE_TIMEOUT_MS = 2500

    private val SAFE_CONVERSATION_ID_REGEX = Regex("""^[A-Za-z0-9._-]{1,128}$""")
    internal val AIPLATFORM_HOST_REGEX = Regex(
        """^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?[.-])*aiplatform(?:[.-][a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\.googleapis\.com$""",
        RegexOption.IGNORE_CASE
    )
    private val ALLOWED_EXACT_PATHS = setOf(
        "/api/ping",
        "/api/update",
        "/api/conversations"
    )

    fun isAiplatformHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return AIPLATFORM_HOST_REGEX.matches(host.trim())
    }

    private val JSON_HEADERS = mapOf(
        "Content-Type" to "application/json; charset=utf-8",
        "Cache-Control" to "no-store",
        "Access-Control-Allow-Origin" to "*"
    )

    private val OPTIONS_HEADERS = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, POST, HEAD, OPTIONS",
        "Access-Control-Allow-Headers" to "Content-Type, Connect-Protocol-Version, X-Agy-Req-Id",
        "Cache-Control" to "no-store"
    )

    private const val MAX_STASHED_BODY_BYTES = 8 * 1024 * 1024
    private const val MAX_STASHED_ENTRIES = 64
    private val stashedBodies = ConcurrentHashMap<String, ByteArray>()

    fun stashRequestBody(reqId: String, bytes: ByteArray) {
        if (reqId.isBlank() || bytes.size > MAX_STASHED_BODY_BYTES) return
        if (stashedBodies.size >= MAX_STASHED_ENTRIES) {
            stashedBodies.clear()
        }
        stashedBodies[reqId] = bytes
    }

    fun takeRequestBody(reqId: String?): ByteArray? {
        if (reqId.isNullOrBlank()) return null
        return stashedBodies.remove(reqId)
    }

    fun isBridgeConnected(snapshot: LinkSnapshot): Boolean {
        return snapshot.kind == LinkKind.WIRED ||
            snapshot.kind == LinkKind.WIRELESS ||
            snapshot.kind == LinkKind.REMOTE_LAN
    }

    fun isLocalVirtualUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = parseSafeUri(url) ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "https") return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host != PORTAL_HOST) return false
        if (uri.port != -1 && uri.port != 443) return false
        val rawPath = uri.rawPath ?: return false
        return rawPath.startsWith(LOCAL_VIRTUAL_PREFIX)
    }

    fun extractBridgeApiPath(url: String?): String? {
        if (!isLocalVirtualUrl(url)) return null
        val uri = parseSafeUri(url!!) ?: return null
        val rawPath = uri.rawPath ?: return null
        if (hasUnsafePathArtifacts(rawPath)) return null

        val subPath = "/" + rawPath.removePrefix(LOCAL_VIRTUAL_PREFIX).trimStart('/')
        if (hasUnsafePathArtifacts(subPath)) return null

        val validEndpoint = when {
            subPath in ALLOWED_EXACT_PATHS -> true
            subPath.startsWith("/api/conversation/") -> {
                val idPart = subPath.removePrefix("/api/conversation/")
                idPart.isNotEmpty() &&
                    !idPart.contains('/') &&
                    idPart != "." &&
                    idPart != ".." &&
                    SAFE_CONVERSATION_ID_REGEX.matches(idPart)
            }
            subPath.startsWith("/api/ls/") -> {
                val rpcPart = subPath.removePrefix("/api/ls/")
                rpcPart.isNotEmpty() && !rpcPart.contains("..")
            }
            else -> false
        }
        if (!validEndpoint) return null

        val rawQuery = uri.rawQuery
        if (rawQuery != null && hasUnsafeQueryArtifacts(rawQuery)) return null
        return if (rawQuery.isNullOrEmpty()) subPath else "$subPath?$rawQuery"
    }

    internal fun routeVirtualRequest(
        url: String?,
        method: String?,
        isForMainFrame: Boolean,
        bridgeConnected: Boolean,
        fetcher: BridgeHttpFetcher
    ): LocalRouteResult? {
        if (url.isNullOrBlank() || isForMainFrame) return null
        if (!isLocalVirtualUrl(url)) return null

        val upperMethod = method?.trim()?.uppercase(Locale.US) ?: "GET"
        if (upperMethod == "OPTIONS") {
            return LocalRouteResult(
                statusCode = 204,
                reasonPhrase = "No Content",
                contentType = "text/plain",
                headers = OPTIONS_HEADERS,
                body = ""
            )
        }

        if (upperMethod != "GET" && upperMethod != "HEAD") {
            return LocalRouteResult(
                statusCode = 405,
                reasonPhrase = "Method Not Allowed",
                contentType = "application/json",
                headers = JSON_HEADERS,
                body = """{"ok":false,"error":"method_not_allowed","fallback":"cloud"}"""
            )
        }

        val bridgePath = extractBridgeApiPath(url)
            ?: return LocalRouteResult(
                statusCode = 404,
                reasonPhrase = "Not Found",
                contentType = "application/json",
                headers = JSON_HEADERS,
                body = """{"ok":false,"error":"not_found","fallback":"cloud"}"""
            )

        if (!bridgeConnected) {
            return fallback503Result()
        }

        val isHead = upperMethod == "HEAD"
        val httpResult = try {
            fetcher.get(bridgePath, BRIDGE_TIMEOUT_MS)
        } catch (_: Throwable) {
            return fallback503Result()
        }

        val status = httpResult.statusCode
        val trimmedBody = httpResult.body.trim()
        return when {
            status in 200..299 && (isHead || isValidJsonPayload(trimmedBody)) -> LocalRouteResult(
                statusCode = 200,
                reasonPhrase = "OK",
                contentType = "application/json",
                headers = JSON_HEADERS,
                body = if (isHead) "" else trimmedBody
            )
            (status == 400 || status == 404) && (isHead || isValidJsonPayload(trimmedBody)) -> LocalRouteResult(
                statusCode = status,
                reasonPhrase = if (status == 400) "Bad Request" else "Not Found",
                contentType = "application/json",
                headers = JSON_HEADERS,
                body = if (isHead) "" else trimmedBody
            )
            else -> fallback503Result()
        }
    }

    fun shouldInterceptRequest(context: Context, request: WebResourceRequest?): WebResourceResponse? {
        if (request == null) return null
        val url = request.url?.toString() ?: return null
        if (!isLocalVirtualUrl(url)) return null

        val connected = isBridgeConnected(LocalChannelMultiplexer.currentSnapshot)
        val upperMethod = request.method?.trim()?.uppercase(Locale.US) ?: "GET"
        val apiPath = extractBridgeApiPath(url)
        if (upperMethod == "POST" && apiPath != null && apiPath.startsWith("/api/ls/") && !request.isForMainFrame) {
            if (!connected) {
                val fb = fallback503Result()
                return WebResourceResponse(
                    fb.contentType,
                    "UTF-8",
                    fb.statusCode,
                    fb.reasonPhrase,
                    fb.headers,
                    ByteArrayInputStream(fb.body.toByteArray(Charsets.UTF_8))
                )
            }
            val reqId = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("X-Agy-Req-Id", ignoreCase = true) }
                ?.value
            val bodyBytes = takeRequestBody(reqId) ?: ByteArray(0)
            val contentType = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value ?: "application/proto"
            val connectVer = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("Connect-Protocol-Version", ignoreCase = true) }
                ?.value ?: "1"
            val streamRes = LocalChannelMultiplexer.openBridgeStreamingPost(
                context = context,
                path = apiPath,
                contentType = contentType,
                connectProtocolVersion = connectVer,
                body = bodyBytes,
                timeoutMs = 60000
            )
            if (streamRes == null || streamRes.statusCode == 503) {
                streamRes?.let { try { it.inputStream.close() } catch (_: Exception) {} }
                val fb = fallback503Result()
                return WebResourceResponse(
                    fb.contentType,
                    "UTF-8",
                    fb.statusCode,
                    fb.reasonPhrase,
                    fb.headers,
                    ByteArrayInputStream(fb.body.toByteArray(Charsets.UTF_8))
                )
            }
            val respHeaders = LinkedHashMap<String, String>()
            for ((k, v) in streamRes.headers) {
                if (!k.equals("Transfer-Encoding", ignoreCase = true) &&
                    !k.equals("Content-Length", ignoreCase = true)
                ) {
                    respHeaders[k] = v
                }
            }
            respHeaders["Access-Control-Allow-Origin"] = "*"
            respHeaders["Cache-Control"] = "no-store"
            return WebResourceResponse(
                streamRes.contentType,
                null,
                streamRes.statusCode,
                streamRes.reasonPhrase,
                respHeaders,
                streamRes.inputStream
            )
        }

        val routed = routeVirtualRequest(
            url = url,
            method = request.method,
            isForMainFrame = request.isForMainFrame,
            bridgeConnected = connected,
            fetcher = BridgeHttpFetcher { path, timeoutMs ->
                LocalChannelMultiplexer.openBridgeHttpConnection(context, path, timeoutMs)
            }
        ) ?: return null

        val bytes = if (routed.body.isEmpty()) ByteArray(0) else routed.body.toByteArray(Charsets.UTF_8)
        val encoding = if (routed.statusCode == 204) null else "UTF-8"
        return WebResourceResponse(
            routed.contentType,
            encoding,
            routed.statusCode,
            routed.reasonPhrase,
            routed.headers,
            ByteArrayInputStream(bytes)
        )
    }

    fun buildAcceleratorJs(
        bridgeConnected: Boolean,
        localRelayPort: Int = LocalChannelMultiplexer.localRelayPort,
        allowRecoverReload: Boolean = false
    ): String {
        val stateLiteral = if (bridgeConnected) "true" else "false"
        val portLiteral = if (localRelayPort > 0) localRelayPort.toString() else "0"
        val recoverLiteral = if (allowRecoverReload) "true" else "false"
        return """
(function() {
    try {
        var host = window.location && window.location.hostname ? String(window.location.hostname).toLowerCase() : '';
        if (host !== '$PORTAL_HOST') return;

        window.__agyLocalBridgeConnected = $stateLiteral;
        if ($portLiteral > 0) {
            window.__agyLocalRelayPort = $portLiteral;
        }
        try {
            if (window.__agyLocalRpc) {
                if (typeof window.__agyLocalRpc.isBridgeConnected === 'function') {
                    window.__agyLocalBridgeConnected = !!window.__agyLocalRpc.isBridgeConnected();
                }
                if (typeof window.__agyLocalRpc.getRelayPort === 'function') {
                    var livePort = Number(window.__agyLocalRpc.getRelayPort()) || 0;
                    if (livePort > 0) window.__agyLocalRelayPort = livePort;
                }
            }
        } catch (e) {}
        if ($recoverLiteral && window.__agyLocalBridgeConnected && window.__agyLocalAccelInstalled) {
            if (typeof window.__agyTryRecoverStuckLoading === 'function') {
                window.__agyTryRecoverStuckLoading();
            }
        }
        if (window.__agyLocalAccelInstalled) return;
        window.__agyLocalAccelInstalled = true;

        window.__agyTryRecoverStuckLoading = function() {
            try {
                if (!window.__agyLocalBridgeConnected) return;
                var overlay = document.querySelector('.loading-overlay');
                var overlayVisible = !!(overlay && overlay.style && overlay.style.display !== 'none' &&
                    window.getComputedStyle(overlay).display !== 'none' &&
                    overlay.offsetParent !== null);
                var dimmedFrame = document.querySelector('iframe.dimmed');
                if (!overlayVisible && !dimmedFrame) return;
                var now = Date.now();
                var prev = 0;
                try { prev = Number(window.sessionStorage.getItem('__agy_lan_recover_ts') || '0') || 0; } catch (e) {}
                if (now - prev < 8000) return;
                try { window.sessionStorage.setItem('__agy_lan_recover_ts', String(now)); } catch (e) {}
                setTimeout(function() {
                    try { window.location.reload(); } catch (e) {}
                }, 120);
            } catch (e) {}
        };

        var LOCAL_PREFIX = 'https://$PORTAL_HOST/__agy_local/api';
        var origFetch = typeof window.fetch === 'function' ? window.fetch.bind(window) : null;
        if (!origFetch) return;

        var localTaskIds = Object.create(null);
        var localTaskMeta = Object.create(null);

        function parseLocalJson(resp) {
            if (!resp) return Promise.resolve(null);
            if (resp.status === 503) {
                window.__agyLocalBridgeConnected = false;
                return Promise.resolve(null);
            }
            if (!resp.ok) return Promise.resolve(null);
            return resp.json().catch(function() { return null; });
        }

        function fetchLocalJson(apiPath) {
            return origFetch(LOCAL_PREFIX + apiPath, {
                method: 'GET',
                cache: 'no-store',
                credentials: 'same-origin'
            }).then(parseLocalJson).catch(function() { return null; });
        }

        function toIsoTimestamp(raw) {
            if (typeof raw === 'string' && raw.length >= 10) return raw;
            if (typeof raw === 'number' && isFinite(raw) && raw > 0) {
                try { return new Date(raw).toISOString(); } catch (e) {}
            }
            return new Date().toISOString();
        }

        function mapItemToTask(agentPrefix, item) {
            var cid = item && item.id ? String(item.id) : '';
            if (!cid) return null;
            var ts = toIsoTimestamp(item.lastModifiedTime);
            var mapped = {
                name: agentPrefix + '/tasks/' + cid,
                title: (item.title && String(item.title).trim()) ? String(item.title) : 'New conversation',
                labels: {
                    'agy-cascade-id': cid,
                    'agy-local-source': String(item.source || 'db+jsonl')
                },
                createTime: ts,
                updateTime: ts,
                statusUpdateTime: ts,
                status: 'IDLE'
            };
            localTaskIds[cid] = true;
            localTaskMeta[cid] = mapped;
            return mapped;
        }

        function extractCascadeId(task) {
            if (!task || typeof task !== 'object') return '';
            if (task.labels && task.labels['agy-cascade-id']) {
                return String(task.labels['agy-cascade-id']);
            }
            var name = task.name ? String(task.name) : '';
            var idx = name.lastIndexOf('/tasks/');
            return idx >= 0 ? name.substring(idx + 7) : '';
        }

        function mergeTasks(agentPrefix, cloudJson, localItems) {
            var cloudTasks = (cloudJson && Array.isArray(cloudJson.tasks)) ? cloudJson.tasks.slice() : [];
            var seen = Object.create(null);
            for (var i = 0; i < cloudTasks.length; i++) {
                var cid = extractCascadeId(cloudTasks[i]);
                if (cid) seen[cid] = true;
            }
            for (var j = 0; j < localItems.length; j++) {
                var item = localItems[j];
                var id = item && item.id ? String(item.id) : '';
                if (!id) continue;
                var taskObj = mapItemToTask(agentPrefix, item);
                if (taskObj && !seen[id]) {
                    seen[id] = true;
                    cloudTasks.push(taskObj);
                }
            }
            var out = {};
            if (cloudJson && typeof cloudJson === 'object') {
                for (var k in cloudJson) {
                    if (Object.prototype.hasOwnProperty.call(cloudJson, k)) out[k] = cloudJson[k];
                }
            }
            out.tasks = cloudTasks;
            return out;
        }

        function buildSseFromConversation(conv) {
            var steps = conv && Array.isArray(conv.steps) ? conv.steps : [];
            var events = [];
            var baseMicros = Date.now() * 1000;
            for (var i = 0; i < steps.length; i++) {
                var step = steps[i] || {};
                var text = step.content != null ? String(step.content) : '';
                var stepType = step.type ? String(step.type).toUpperCase() : '';
                var tools = Array.isArray(step.tools) && step.tools.length > 0
                    ? '\n\n[Tools: ' + step.tools.join(', ') + ']'
                    : '';
                var payloadStep = stepType === 'USER_INPUT'
                    ? { userInput: { contentList: { contents: [ { text: { text: text } } ] } } }
                    : { modelOutput: { content: [ { text: { text: text + tools } } ] } };
                events.push({
                    seqNum: String(i + 1),
                    timestampMicros: String(baseMicros + i),
                    eventId: 'local-' + String(i + 1),
                    step: payloadStep
                });
            }
            return 'data: ' + JSON.stringify({ events: events, taskCompleted: true }) + '\n\n';
        }

        function makeJsonResponse(obj) {
            return new Response(JSON.stringify(obj), {
                status: 200,
                headers: { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' }
            });
        }

        window.__agyLocalAccel = {
            ping: function() { return fetchLocalJson('/ping'); },
            listConversations: function(q, limit) {
                var lim = typeof limit === 'number' && limit > 0 ? Math.floor(limit) : 50;
                var query = '/conversations?limit=' + lim + (q ? '&q=' + encodeURIComponent(String(q)) : '');
                return fetchLocalJson(query);
            },
            getConversation: function(id) {
                if (!id) return Promise.resolve(null);
                return fetchLocalJson('/conversation/' + encodeURIComponent(String(id)) + '?limitBytes=131072');
            }
        };

        window.fetch = function(input, init) {
            try {
                if (!window.__agyLocalBridgeConnected) {
                    return origFetch.apply(this, arguments);
                }
                var method = (init && init.method)
                    ? String(init.method).toUpperCase()
                    : (input && typeof input === 'object' && input.method ? String(input.method).toUpperCase() : 'GET');
                if (method !== 'GET') {
                    return origFetch.apply(this, arguments);
                }
                var urlStr = typeof input === 'string'
                    ? input
                    : (input && typeof input === 'object'
                        ? (input.url ? String(input.url) : (input.href ? String(input.href) : ''))
                        : '');
                if (!urlStr || urlStr.indexOf('https://') !== 0) {
                    return origFetch.apply(this, arguments);
                }

                var parsed = null;
                try { parsed = new URL(urlStr); } catch (e) { return origFetch.apply(this, arguments); }
                var apiHost = parsed.hostname ? parsed.hostname.toLowerCase() : '';
                if (!/^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?[.-])*aiplatform(?:[.-][a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\.googleapis\.com$/i.test(apiHost)) {
                    return origFetch.apply(this, arguments);
                }

                var path = parsed.pathname || '';
                var listMatch = /^\/v1beta1\/(projects\/[^/]+\/locations\/[^/]+\/agents\/[^/]+)\/tasks$/.exec(path);
                if (listMatch && !parsed.searchParams.get('pageToken')) {
                    var agentPrefix = listMatch[1];
                    var cloudPromise = origFetch.apply(this, arguments);
                    var localPromise = fetchLocalJson('/conversations?limit=50');

                    return localPromise.then(function(localJson) {
                        if (!localJson || !localJson.ok || !Array.isArray(localJson.items) || localJson.items.length === 0) {
                            return cloudPromise;
                        }
                        var timeoutPromise = new Promise(function(resolve) {
                            setTimeout(function() { resolve('__TIMEOUT__'); }, 350);
                        });
                        return Promise.race([
                            cloudPromise.then(function(res) { return res; }).catch(function() { return null; }),
                            timeoutPromise
                        ]).then(function(raceWinner) {
                            if (raceWinner && raceWinner !== '__TIMEOUT__' && raceWinner.ok) {
                                return raceWinner.clone().json().then(function(cloudJson) {
                                    return makeJsonResponse(mergeTasks(agentPrefix, cloudJson, localJson.items));
                                }).catch(function() {
                                    return raceWinner;
                                });
                            }
                            var mapped = [];
                            for (var i = 0; i < localJson.items.length; i++) {
                                var t = mapItemToTask(agentPrefix, localJson.items[i]);
                                if (t) mapped.push(t);
                            }
                            if (mapped.length === 0) {
                                return (raceWinner && raceWinner !== '__TIMEOUT__') ? raceWinner : cloudPromise;
                            }
                            return makeJsonResponse({ tasks: mapped });
                        });
                    }).catch(function() {
                        return cloudPromise;
                    });
                }

                var streamMatch = /^\/v1beta1\/(projects\/[^/]+\/locations\/[^/]+\/agents\/[^/]+\/tasks\/([^/:]+)):stream$/.exec(path);
                if (streamMatch) {
                    var streamTaskId = streamMatch[2];
                    var origArgs = arguments;
                    var selfCtx = this;
                    return fetchLocalJson('/conversation/' + encodeURIComponent(streamTaskId) + '?limitBytes=131072').then(function(conv) {
                        if (conv && conv.ok && Array.isArray(conv.steps) && conv.steps.length > 0) {
                            return new Response(buildSseFromConversation(conv), {
                                status: 200,
                                headers: {
                                    'Content-Type': 'text/event-stream; charset=utf-8',
                                    'Cache-Control': 'no-store'
                                }
                            });
                        }
                        return origFetch.apply(selfCtx, origArgs);
                    }).catch(function() {
                        return origFetch.apply(selfCtx, origArgs);
                    });
                }

                var taskMatch = /^\/v1beta1\/(projects\/[^/]+\/locations\/[^/]+\/agents\/[^/]+)\/tasks\/([^/:]+)$/.exec(path);
                if (taskMatch) {
                    var singleAgent = taskMatch[1];
                    var singleId = taskMatch[2];
                    if (localTaskIds[singleId] && localTaskMeta[singleId]) {
                        return Promise.resolve(makeJsonResponse(localTaskMeta[singleId]));
                    }
                    var singleArgs = arguments;
                    var singleCtx = this;
                    return fetchLocalJson('/conversation/' + encodeURIComponent(singleId) + '?limitBytes=65536').then(function(conv) {
                        if (conv && conv.ok) {
                            var taskObj = mapItemToTask(singleAgent, {
                                id: conv.id || singleId,
                                title: conv.title,
                                source: 'db+jsonl'
                            });
                            if (taskObj) return makeJsonResponse(taskObj);
                        }
                        return origFetch.apply(singleCtx, singleArgs);
                    }).catch(function() {
                        return origFetch.apply(singleCtx, singleArgs);
                    });
                }

                return origFetch.apply(this, arguments);
            } catch (e) {
                return origFetch.apply(this, arguments);
            }
        };

        // Direct local LanguageServer router for Remote Control MessagePort RPCs
        if (!window.__agyMcRouterInstalled && typeof window.MessageChannel === 'function') {
            window.__agyMcRouterInstalled = true;
            var OrigMessageChannel = window.MessageChannel;
            var localReqSeq = 0;

            function uint8ToBase64(u8) {
                if (!u8 || !u8.length) return '';
                var parts = [];
                for (var i = 0; i < u8.length; i += 8192) {
                    var slice = u8.subarray(i, Math.min(i + 8192, u8.length));
                    parts.push(String.fromCharCode.apply(null, slice));
                }
                return btoa(parts.join(''));
            }

            function isAlreadyConnectEnveloped(u8) {
                if (!u8 || u8.length < 5) return false;
                if (u8[0] !== 0 && u8[0] !== 1) return false;
                var frameLen = ((u8[1] << 24) | (u8[2] << 16) | (u8[3] << 8) | u8[4]) >>> 0;
                return frameLen === (u8.length - 5);
            }

            function wrapConnectEnvelope(u8) {
                var body = u8 || new Uint8Array(0);
                if (isAlreadyConnectEnveloped(body)) return body;
                var n = body.length;
                var out = new Uint8Array(5 + n);
                out[0] = 0;
                out[1] = (n >>> 24) & 255;
                out[2] = (n >>> 16) & 255;
                out[3] = (n >>> 8) & 255;
                out[4] = n & 255;
                if (n > 0) out.set(body, 5);
                return out;
            }

            function appendBytes(a, b) {
                if (!a || !a.length) return b;
                if (!b || !b.length) return a;
                var merged = new Uint8Array(a.length + b.length);
                merged.set(a, 0);
                merged.set(b, a.length);
                return merged;
            }

            var localSuccessCount = 0;
            var localRevealScheduled = false;
            function maybeRevealLocalWorkspace() {
                localSuccessCount++;
                if (localSuccessCount < 2 || localRevealScheduled) return;
                localRevealScheduled = true;
                setTimeout(function() {
                    try {
                        if (!window.__agyLocalBridgeConnected) return;
                        var iframes = document.querySelectorAll('iframe.dimmed');
                        for (var i = 0; i < iframes.length; i++) {
                            iframes[i].classList.remove('dimmed');
                        }
                        var overlays = document.querySelectorAll('.loading-overlay');
                        for (var j = 0; j < overlays.length; j++) {
                            overlays[j].style.display = 'none';
                        }
                    } catch (e) {}
                }, 400);
            }

            function normalizeBase64(b64) {
                if (!b64 || typeof b64 !== 'string') return '';
                var s = b64.replace(/-/g, '+').replace(/_/g, '/').replace(/\s+/g, '');
                var mod = s.length % 4;
                if (mod === 2) s += '==';
                else if (mod === 3) s += '=';
                return s;
            }

            function extractHeaderFromPairs(headersField, targetName) {
                if (!headersField) return '';
                var target = String(targetName || '').toLowerCase();
                if (Array.isArray(headersField)) {
                    for (var i = 0; i < headersField.length; i++) {
                        var pair = headersField[i];
                        if (Array.isArray(pair) && pair.length >= 2 && String(pair[0] || '').toLowerCase() === target) {
                            return String(pair[1] || '');
                        }
                    }
                } else if (typeof headersField === 'object') {
                    for (var k in headersField) {
                        if (Object.prototype.hasOwnProperty.call(headersField, k) && k.toLowerCase() === target) {
                            return String(headersField[k] || '');
                        }
                    }
                }
                return '';
            }

            function base64ToUint8(b64) {
                var clean = normalizeBase64(b64);
                if (!clean) return new Uint8Array(0);
                var bin = atob(clean);
                var n = bin.length;
                var out = new Uint8Array(n);
                for (var i = 0; i < n; i++) out[i] = bin.charCodeAt(i);
                return out;
            }

            var muxWs = null;
            var muxWsConnecting = false;
            var muxWsWaiters = [];
            var muxNextId = 1;
            var muxInflight = Object.create(null);

            function flushMuxWaiters(ws, err) {
                var list = muxWsWaiters.splice(0, muxWsWaiters.length);
                for (var i = 0; i < list.length; i++) {
                    try { list[i](ws, err); } catch (e) {}
                }
            }

            function getMuxSocket(cb) {
                var port = window.__agyLocalRelayPort || 0;
                if (!port || typeof WebSocket !== 'function') {
                    cb(null, new Error('no_mux_port'));
                    return;
                }
                if (muxWs && muxWs.readyState === 1) {
                    cb(muxWs, null);
                    return;
                }
                muxWsWaiters.push(cb);
                if (muxWsConnecting) return;
                muxWsConnecting = true;
                try {
                    var ws = new WebSocket('ws://127.0.0.1:' + port + '/__agy_ls_mux');
                    muxWs = ws;
                    ws.onopen = function() {
                        muxWsConnecting = false;
                        flushMuxWaiters(ws, null);
                    };
                    ws.onmessage = function(ev) {
                        var msg = null;
                        try { msg = JSON.parse(ev.data); } catch (e) { return; }
                        var entry = muxInflight[msg.id];
                        if (!entry) return;
                        if (msg.t === 'hdr') {
                            entry.status = msg.status || 200;
                            entry.headers = { 'content-type': msg.ct || 'application/proto' };
                            if (entry.status >= 200 && entry.status < 300) {
                                maybeRevealLocalWorkspace();
                            }
                            if (typeof entry.onHdr === 'function') {
                                entry.onHdr(entry.status, msg.ct || 'application/proto');
                            }
                        } else if (msg.t === 'data') {
                            if (typeof entry.onData === 'function') {
                                entry.onData(msg.b64 || '');
                            } else {
                                var chunk = base64ToUint8(msg.b64 || '');
                                if (entry.isStream) {
                                    if (chunk.length > 0) {
                                        entry.emittedAny = true;
                                        var h = entry.sentHeaders ? undefined : entry.headers;
                                        entry.sentHeaders = true;
                                        entry.p1.postMessage({
                                            sessionId: entry.sessionId,
                                            id: entry.msgId,
                                            kind: 'data',
                                            chunk: chunk,
                                            headers: h
                                        }, [chunk.buffer]);
                                    }
                                } else {
                                    entry.chunks = appendBytes(entry.chunks, chunk);
                                }
                            }
                        } else if (msg.t === 'end') {
                            delete muxInflight[msg.id];
                            if (typeof entry.onEnd === 'function') {
                                entry.onEnd();
                            } else if (entry.isStream) {
                                entry.p1.postMessage({ sessionId: entry.sessionId, id: entry.msgId, kind: 'done' });
                            } else {
                                var full = entry.chunks || new Uint8Array(0);
                                if (entry.status >= 400) {
                                    var errTxt = '';
                                    try { errTxt = new TextDecoder().decode(full); } catch (e) {}
                                    entry.p1.postMessage({
                                        sessionId: entry.sessionId,
                                        id: entry.msgId,
                                        kind: 'error',
                                        status: entry.status,
                                        errorText: errTxt || ('HTTP ' + entry.status)
                                    });
                                } else {
                                    entry.emittedAny = true;
                                    entry.p1.postMessage({
                                        sessionId: entry.sessionId,
                                        id: entry.msgId,
                                        kind: 'data',
                                        chunk: full,
                                        headers: entry.headers
                                    }, [full.buffer]);
                                }
                            }
                            entry.onFinish();
                        } else if (msg.t === 'err') {
                            delete muxInflight[msg.id];
                            entry.onError(new Error(msg.msg || 'mux_err'), entry.emittedAny);
                        }
                    };
                    ws.onerror = function() {
                        muxWsConnecting = false;
                        if (muxWs === ws) muxWs = null;
                        flushMuxWaiters(null, new Error('ws_error'));
                    };
                    ws.onclose = function() {
                        muxWsConnecting = false;
                        if (muxWs === ws) muxWs = null;
                        flushMuxWaiters(null, new Error('ws_closed'));
                        var keys = Object.keys(muxInflight);
                        for (var i = 0; i < keys.length; i++) {
                            var ent = muxInflight[keys[i]];
                            delete muxInflight[keys[i]];
                            if (ent) ent.onError(new Error('ws_closed'), ent.emittedAny);
                        }
                    };
                } catch (e) {
                    muxWsConnecting = false;
                    muxWs = null;
                    flushMuxWaiters(null, e);
                }
            }

            window.MessageChannel = function() {
                var mc = new OrigMessageChannel();
                var p1 = mc.port1;
                var origHandler = null;
                var localAborts = Object.create(null);

                function handleLocalOrFallback(ev) {
                    var d = ev && ev.data;
                    if (!d || typeof d !== 'object' || typeof d.sessionId !== 'string' || typeof d.id !== 'number') {
                        return origHandler ? origHandler.call(p1, ev) : undefined;
                    }
                    if (d.kind === 'cancel') {
                        var acCancel = localAborts[d.id];
                        if (acCancel) {
                            delete localAborts[d.id];
                            try { acCancel.abort(); } catch (e) {}
                            return;
                        }
                        return origHandler ? origHandler.call(p1, ev) : undefined;
                    }
                    if ((d.kind !== 'unary' && d.kind !== 'stream') ||
                        !window.__agyLocalBridgeConnected ||
                        typeof d.path !== 'string' ||
                        d.path.indexOf('/exa.language_server_pb.') !== 0) {
                        return origHandler ? origHandler.call(p1, ev) : undefined;
                    }

                    var isStream = (d.kind === 'stream');
                    var rawBody = d.body instanceof Uint8Array ? d.body : (d.body ? new Uint8Array(d.body) : new Uint8Array(0));
                    var wireBody = isStream ? wrapConnectEnvelope(rawBody) : rawBody;
                    var inCt = (d.headers && (d.headers['content-type'] || d.headers['Content-Type'])) || 'application/proto';
                    var outCt = isStream
                        ? (inCt.indexOf('connect+') >= 0 ? inCt : (inCt.indexOf('json') >= 0 ? 'application/connect+json' : 'application/connect+proto'))
                        : inCt;

                    if (window.__agyLocalRelayPort > 0 && typeof WebSocket === 'function') {
                        var muxId = muxNextId++;
                        var aborted = false;
                        localAborts[d.id] = {
                            abort: function() {
                                aborted = true;
                                if (muxInflight[muxId]) {
                                    delete muxInflight[muxId];
                                    if (muxWs && muxWs.readyState === 1) {
                                        try { muxWs.send(JSON.stringify({ t: 'abort', id: muxId })); } catch (e) {}
                                    }
                                }
                            }
                        };
                        getMuxSocket(function(ws, err) {
                            if (aborted) return;
                            if (!ws || err) {
                                if (localAborts[d.id]) delete localAborts[d.id];
                                if (origHandler) { try { origHandler.call(p1, ev); return; } catch (e) {} }
                                p1.postMessage({ sessionId: d.sessionId, id: d.id, kind: 'error', status: 503, errorText: String(err || 'ws_unavailable') });
                                return;
                            }
                            muxInflight[muxId] = {
                                id: muxId,
                                p1: p1,
                                sessionId: d.sessionId,
                                msgId: d.id,
                                isStream: isStream,
                                status: 200,
                                headers: { 'content-type': outCt },
                                sentHeaders: false,
                                emittedAny: false,
                                chunks: null,
                                onFinish: function() {
                                    if (localAborts[d.id]) delete localAborts[d.id];
                                },
                                onError: function(errObj, emitted) {
                                    if (localAborts[d.id]) delete localAborts[d.id];
                                    if (aborted) return;
                                    if (!emitted && origHandler) {
                                        try { origHandler.call(p1, ev); return; } catch (e) {}
                                    }
                                    p1.postMessage({
                                        sessionId: d.sessionId,
                                        id: d.id,
                                        kind: 'error',
                                        status: 503,
                                        errorText: String(errObj || 'mux_err')
                                    });
                                }
                            };
                            try {
                                ws.send(JSON.stringify({
                                    t: 'req',
                                    id: muxId,
                                    path: d.path,
                                    ct: outCt,
                                    b64: uint8ToBase64(wireBody)
                                }));
                            } catch (sendErr) {
                                var ent = muxInflight[muxId];
                                delete muxInflight[muxId];
                                if (ent) ent.onError(sendErr, false);
                            }
                        });
                        return;
                    }

                    if (!window.__agyLocalRpc) {
                        return origHandler ? origHandler.call(p1, ev) : undefined;
                    }

                    var reqId = 'ls_' + (++localReqSeq) + '_' + d.id;
                    var ac = typeof AbortController === 'function' ? new AbortController() : null;
                    if (ac) localAborts[d.id] = ac;

                    try {
                        window.__agyLocalRpc.stashBody(reqId, uint8ToBase64(wireBody));
                    } catch (e) {
                        if (ac) delete localAborts[d.id];
                        return origHandler ? origHandler.call(p1, ev) : undefined;
                    }

                    var reqHeaders = {
                        'Content-Type': outCt,
                        'Connect-Protocol-Version': '1',
                        'X-Agy-Req-Id': reqId
                    };

                    var emittedAny = false;
                    origFetch(LOCAL_PREFIX + '/ls' + d.path, {
                        method: 'POST',
                        headers: reqHeaders,
                        credentials: 'same-origin',
                        cache: 'no-store',
                        signal: ac ? ac.signal : undefined
                    }).then(function(resp) {
                        if (!resp || resp.status === 503 || resp.status === 502) {
                            throw new Error('local_ls_unavailable');
                        }
                        var outHeaders = {};
                        resp.headers.forEach(function(v, k) { outHeaders[k] = v; });

                        if (!isStream) {
                            return resp.arrayBuffer().then(function(ab) {
                                if (ac && ac.signal.aborted) return;
                                var bytes = new Uint8Array(ab);
                                if (!resp.ok) {
                                    var errMsg = '';
                                    try { errMsg = new TextDecoder().decode(bytes); } catch (e) {}
                                    p1.postMessage({
                                        sessionId: d.sessionId,
                                        id: d.id,
                                        kind: 'error',
                                        status: resp.status,
                                        errorText: errMsg || ('HTTP ' + resp.status)
                                    });
                                    return;
                                }
                                emittedAny = true;
                                p1.postMessage({
                                    sessionId: d.sessionId,
                                    id: d.id,
                                    kind: 'data',
                                    chunk: bytes,
                                    headers: outHeaders
                                }, [bytes.buffer]);
                            });
                        }

                        if (!resp.body || typeof resp.body.getReader !== 'function') {
                            throw new Error('no_stream_reader');
                        }
                        var reader = resp.body.getReader();
                        var sentHeaders = false;

                        function pump() {
                            return reader.read().then(function(step) {
                                if (ac && ac.signal.aborted) return;
                                if (step.value && step.value.length) {
                                    emittedAny = true;
                                    var hToSend = sentHeaders ? undefined : outHeaders;
                                    sentHeaders = true;
                                    var chunk = step.value;
                                    p1.postMessage({
                                        sessionId: d.sessionId,
                                        id: d.id,
                                        kind: 'data',
                                        chunk: chunk,
                                        headers: hToSend
                                    }, [chunk.buffer]);
                                }
                                if (step.done) {
                                    p1.postMessage({ sessionId: d.sessionId, id: d.id, kind: 'done' });
                                    return;
                                }
                                return pump();
                            });
                        }
                        return pump();
                    }).catch(function(err) {
                        if (ac && ac.signal.aborted) return;
                        if (!emittedAny && origHandler) {
                            try { origHandler.call(p1, ev); return; } catch (e) {}
                        }
                        p1.postMessage({
                            sessionId: d.sessionId,
                            id: d.id,
                            kind: 'error',
                            status: 503,
                            errorText: String(err || 'local_ls_error')
                        });
                    }).finally(function() {
                        if (localAborts[d.id] === ac) delete localAborts[d.id];
                    });
                }

                try {
                    Object.defineProperty(p1, 'onmessage', {
                        configurable: true,
                        enumerable: true,
                        get: function() { return origHandler; },
                        set: function(fn) {
                            origHandler = typeof fn === 'function' ? fn : null;
                            MessagePort.prototype.__lookupSetter__('onmessage').call(p1, origHandler ? handleLocalOrFallback : null);
                        }
                    });
                } catch (e) {}
                return mc;
            };

            // Intercept new-generation main-frame ProxyCommand / StreamProxyCommand XHR RPCs
            if (typeof window.XMLHttpRequest === 'function' && window.XMLHttpRequest.prototype) {
                var XhrProto = window.XMLHttpRequest.prototype;
                var origXhrOpen = XhrProto.open;
                var origXhrSetHeader = XhrProto.setRequestHeader;
                var origXhrSend = XhrProto.send;
                var origXhrAbort = XhrProto.abort;
                var PROXY_CMD_RE = /\/\${'$'}rpc\/devtools_jetski_boq_api_proto\.ApiService\/(ProxyCommand|StreamProxyCommand)(?:\?|$)/;

                function refreshLiveBridgeState() {
                    try {
                        if (window.__agyLocalRpc) {
                            if (typeof window.__agyLocalRpc.isBridgeConnected === 'function') {
                                window.__agyLocalBridgeConnected = !!window.__agyLocalRpc.isBridgeConnected();
                            }
                            if (typeof window.__agyLocalRpc.getRelayPort === 'function') {
                                var lp = Number(window.__agyLocalRpc.getRelayPort()) || 0;
                                if (lp > 0) window.__agyLocalRelayPort = lp;
                            }
                        }
                    } catch (e) {}
                }

                XhrProto.open = function(method, url) {
                    this.__agyXhrMethod = String(method || '').toUpperCase();
                    this.__agyXhrUrl = String(url || '');
                    this.__agyXhrReqHeaders = Object.create(null);
                    this.__agyXhrAbortFn = null;
                    return origXhrOpen.apply(this, arguments);
                };

                XhrProto.setRequestHeader = function(name, value) {
                    if (this.__agyXhrReqHeaders && name != null) {
                        this.__agyXhrReqHeaders[String(name).toLowerCase()] = String(value || '');
                    }
                    return origXhrSetHeader.apply(this, arguments);
                };

                XhrProto.abort = function() {
                    if (typeof this.__agyXhrAbortFn === 'function') {
                        var fn = this.__agyXhrAbortFn;
                        this.__agyXhrAbortFn = null;
                        try { fn(); } catch (e) {}
                        return;
                    }
                    return origXhrAbort.apply(this, arguments);
                };

                XhrProto.send = function(body) {
                    var xhr = this;
                    var url = xhr.__agyXhrUrl || '';
                    if (xhr.__agyXhrMethod !== 'POST' || !url) {
                        return origXhrSend.apply(xhr, arguments);
                    }
                    var m = PROXY_CMD_RE.exec(url);
                    if (!m) {
                        return origXhrSend.apply(xhr, arguments);
                    }

                    refreshLiveBridgeState();
                    if (!window.__agyLocalBridgeConnected || !(window.__agyLocalRelayPort > 0) || typeof WebSocket !== 'function') {
                        return origXhrSend.apply(xhr, arguments);
                    }

                    var parsed = null;
                    try {
                        if (typeof body === 'string' && body.length > 2) {
                            parsed = JSON.parse(body);
                        }
                    } catch (e) {}
                    if (!Array.isArray(parsed) || parsed.length < 2) {
                        return origXhrSend.apply(xhr, arguments);
                    }

                    var rpcPath = parsed[1];
                    if (typeof rpcPath !== 'string' || rpcPath.indexOf('/exa.language_server_pb.') !== 0) {
                        return origXhrSend.apply(xhr, arguments);
                    }

                    var isStream = (m[1] === 'StreamProxyCommand');
                    var inCt = extractHeaderFromPairs(parsed[3], 'content-type') ||
                        (isStream ? 'application/connect+proto' : 'application/proto');
                    var outCt = isStream
                        ? (inCt.indexOf('connect+') >= 0 ? inCt : (inCt.indexOf('json') >= 0 ? 'application/connect+json' : 'application/connect+proto'))
                        : inCt;
                    var rawB64 = (typeof parsed[2] === 'string') ? normalizeBase64(parsed[2]) : '';
                    var wireB64 = rawB64;
                    if (!isStream && !rawB64 && outCt.toLowerCase().indexOf('json') >= 0) {
                        wireB64 = 'e30=';
                    } else if (isStream) {
                        try {
                            var rawBytes = rawB64 ? base64ToUint8(rawB64) : new Uint8Array(0);
                            var wrapped = wrapConnectEnvelope(rawBytes);
                            wireB64 = uint8ToBase64(wrapped);
                        } catch (e) {
                            return origXhrSend.apply(xhr, arguments);
                        }
                    }

                    var state = {
                        readyState: 1,
                        status: 0,
                        statusText: '',
                        responseText: '',
                        responseHeaders: { 'content-type': 'application/json+protobuf' }
                    };
                    var overriddenProps = [
                        'readyState', 'status', 'statusText', 'responseText', 'response',
                        'responseURL', 'getResponseHeader', 'getAllResponseHeaders'
                    ];
                    var cleared = false;
                    function clearOverrides() {
                        if (cleared) return;
                        cleared = true;
                        for (var i = 0; i < overriddenProps.length; i++) {
                            try { delete xhr[overriddenProps[i]]; } catch (e) {}
                        }
                    }

                    function defineProp(name, getter) {
                        Object.defineProperty(xhr, name, {
                            configurable: true,
                            enumerable: true,
                            get: getter
                        });
                    }
                    try {
                        defineProp('readyState', function() { return state.readyState; });
                        defineProp('status', function() { return state.status; });
                        defineProp('statusText', function() { return state.statusText; });
                        defineProp('responseText', function() { return state.responseText; });
                        defineProp('response', function() { return state.responseText; });
                        defineProp('responseURL', function() { return url; });
                        Object.defineProperty(xhr, 'getResponseHeader', {
                            configurable: true,
                            value: function(hName) {
                                var key = String(hName || '').toLowerCase();
                                return Object.prototype.hasOwnProperty.call(state.responseHeaders, key)
                                    ? state.responseHeaders[key]
                                    : null;
                            }
                        });
                        Object.defineProperty(xhr, 'getAllResponseHeaders', {
                            configurable: true,
                            value: function() {
                                var lines = [];
                                for (var k in state.responseHeaders) {
                                    if (Object.prototype.hasOwnProperty.call(state.responseHeaders, k)) {
                                        lines.push(k + ': ' + state.responseHeaders[k]);
                                    }
                                }
                                return lines.join('\r\n');
                            }
                        });
                    } catch (defErr) {
                        clearOverrides();
                        return origXhrSend.apply(xhr, arguments);
                    }

                    function emitEvent(type) {
                        try {
                            xhr.dispatchEvent(new Event(type));
                        } catch (e) {}
                    }

                    var muxId = muxNextId++;
                    var aborted = false;
                    var finished = false;
                    var emittedCount = 0;
                    var streamOpened = false;
                    var respStatus = 200;
                    var respCt = outCt;
                    var unaryChunks = null;

                    function fallbackToCloud() {
                        if (aborted || finished || emittedCount > 0) return;
                        finished = true;
                        xhr.__agyXhrAbortFn = null;
                        clearOverrides();
                        try {
                            origXhrSend.call(xhr, body);
                        } catch (e) {}
                    }

                    xhr.__agyXhrAbortFn = function() {
                        if (aborted || finished) return;
                        aborted = true;
                        finished = true;
                        if (muxInflight[muxId]) {
                            delete muxInflight[muxId];
                            if (muxWs && muxWs.readyState === 1) {
                                try { muxWs.send(JSON.stringify({ t: 'abort', id: muxId })); } catch (e) {}
                            }
                        }
                        state.readyState = 4;
                        emitEvent('readystatechange');
                        emitEvent('abort');
                        emitEvent('loadend');
                    };

                    getMuxSocket(function(ws, err) {
                        if (aborted || finished) return;
                        if (!ws || err) {
                            fallbackToCloud();
                            return;
                        }
                        muxInflight[muxId] = {
                            id: muxId,
                            isStream: isStream,
                            status: 200,
                            emittedAny: false,
                            onHdr: function(st, ct) {
                                respStatus = st || 200;
                                respCt = ct || outCt;
                                if (isStream && respStatus >= 200 && respStatus < 300) {
                                    state.status = respStatus;
                                    state.statusText = 'OK';
                                    state.responseHeaders['content-type'] = 'application/json+protobuf';
                                    state.readyState = 2;
                                    emitEvent('readystatechange');
                                    streamOpened = true;
                                    state.responseText = '[[';
                                    state.readyState = 3;
                                    emitEvent('readystatechange');
                                }
                            },
                            onData: function(chunkB64) {
                                if (aborted || finished) return;
                                if (!chunkB64) return;
                                if (isStream) {
                                    if (respStatus >= 400) return;
                                    if (!streamOpened) {
                                        state.status = respStatus;
                                        state.statusText = 'OK';
                                        state.responseHeaders['content-type'] = 'application/json+protobuf';
                                        state.readyState = 2;
                                        emitEvent('readystatechange');
                                        streamOpened = true;
                                        state.responseText = '[[';
                                    }
                                    var frameHeaders = emittedCount === 0 ? [['content-type', respCt]] : [];
                                    var elem = JSON.stringify([normalizeBase64(chunkB64), frameHeaders]);
                                    state.responseText += (emittedCount > 0 ? ',' : '') + elem;
                                    emittedCount++;
                                    this.emittedAny = true;
                                    state.readyState = 3;
                                    emitEvent('readystatechange');
                                } else {
                                    unaryChunks = appendBytes(unaryChunks, base64ToUint8(chunkB64));
                                }
                            },
                            onEnd: function() {
                                if (aborted || finished) return;
                                if (isStream) {
                                    if (!streamOpened && respStatus >= 400) {
                                        fallbackToCloud();
                                        return;
                                    }
                                    finished = true;
                                    xhr.__agyXhrAbortFn = null;
                                    if (!streamOpened) {
                                        state.status = respStatus;
                                        state.statusText = 'OK';
                                        state.responseHeaders['content-type'] = 'application/json+protobuf';
                                        state.responseText = '[[]]';
                                    } else {
                                        state.responseText += ']]';
                                    }
                                    state.readyState = 4;
                                    emitEvent('readystatechange');
                                    emitEvent('load');
                                    emitEvent('loadend');
                                } else {
                                    if (respStatus === 502 || respStatus === 503) {
                                        fallbackToCloud();
                                        return;
                                    }
                                    finished = true;
                                    xhr.__agyXhrAbortFn = null;
                                    var full = unaryChunks || new Uint8Array(0);
                                    if (respStatus >= 400) {
                                        state.status = respStatus;
                                        state.statusText = 'HTTP ' + respStatus;
                                        state.responseHeaders['content-type'] = 'application/json+protobuf';
                                        state.responseText = '';
                                    } else {
                                        emittedCount = 1;
                                        state.status = respStatus;
                                        state.statusText = 'OK';
                                        state.responseHeaders['content-type'] = 'application/json+protobuf';
                                        state.responseText = JSON.stringify([
                                            uint8ToBase64(full),
                                            [['content-type', respCt]]
                                        ]);
                                    }
                                    state.readyState = 2;
                                    emitEvent('readystatechange');
                                    state.readyState = 4;
                                    emitEvent('readystatechange');
                                    emitEvent('load');
                                    emitEvent('loadend');
                                }
                            },
                            onFinish: function() {},
                            onError: function(errObj, emitted) {
                                if (aborted || finished) return;
                                if (!emitted && emittedCount === 0) {
                                    fallbackToCloud();
                                    return;
                                }
                                finished = true;
                                xhr.__agyXhrAbortFn = null;
                                state.status = 0;
                                state.readyState = 4;
                                emitEvent('readystatechange');
                                emitEvent('error');
                                emitEvent('loadend');
                            }
                        };
                        try {
                            ws.send(JSON.stringify({
                                t: 'req',
                                id: muxId,
                                path: rpcPath,
                                ct: outCt,
                                b64: wireB64
                            }));
                        } catch (sendErr) {
                            delete muxInflight[muxId];
                            fallbackToCloud();
                        }
                    });
                };
            }
        }
    } catch (e) {}
})();
        """.trimIndent()
    }

    private fun fallback503Result(): LocalRouteResult {
        return LocalRouteResult(
            statusCode = 503,
            reasonPhrase = "Service Unavailable",
            contentType = "application/json",
            headers = JSON_HEADERS,
            body = FALLBACK_CLOUD_BODY
        )
    }

    private fun isValidJsonPayload(trimmed: String): Boolean {
        if (trimmed.isEmpty()) return false
        return (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
            (trimmed.startsWith("[") && trimmed.endsWith("]"))
    }

    private fun parseSafeUri(raw: String): URI? {
        for (ch in raw) {
            if (ch == '\u0000' || ch == '\\' || ch.code < 0x20 || ch.code == 0x7F) return null
        }
        return try {
            URI(raw.trim())
        } catch (_: Exception) {
            null
        }
    }

    private fun hasUnsafePathArtifacts(path: String): Boolean {
        if (path.contains("..") || path.contains('\\') || path.contains('\u0000')) return true
        val lower = path.lowercase(Locale.US)
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00")) {
            return true
        }
        return false
    }

    private fun hasUnsafeQueryArtifacts(query: String): Boolean {
        for (ch in query) {
            if (ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F) return true
        }
        return query.lowercase(Locale.US).contains("%00")
    }
}
