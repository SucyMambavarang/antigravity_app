package com.example.antigravity

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

sealed interface NavDecision {
    data object ALLOW : NavDecision
    data class REDIRECT(val targetUrl: String) : NavDecision
}

object AccountSessionGuard {
    const val PORTAL_HOST = "antigravity.google.com"
    const val ACCOUNTS_HOST = "accounts.google.com"
    const val DEFAULT_PORTAL_URL = "https://antigravity.google.com"
    const val LOCAL_VIRTUAL_PREFIX = "/__agy_local/"
    const val SESSION_STORAGE_KEY = "agy.oauth.last_session_index"

    private const val YOUTUBE_ACCOUNTS_HOST = "accounts.youtube.com"
    private const val BRIDGE_PORT = 8765

    private val ACCOUNT_ROOT_TRAILING_SLASH_REGEX = Regex("""^/u/(\d+)/$""")
    private val ACCOUNT_ROOT_EXACT_REGEX = Regex("""^/u/(\d+)$""")
    private val ACCOUNT_SUBPATH_REGEX = Regex("""^/u/(\d+)/(.+)$""")
    private val PATH_INDEX_REGEX = Regex("""^/u/(\d+)(?:/|$)""")
    private val ACCOUNT_PREFIX_CASE_REGEX = Regex("""^/[uU]/(\d+)(/.*)?$""")
    private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    private val SPECIAL_CASE_PREFIXES = listOf(
        "/oauth",
        "/continue",
        "/signin",
        "/__agy_local",
        "/environments",
        "/r",
        "/remote",
        "/_",
        "/favicon.ico",
        "/robots.txt",
        "/manifest.json"
    )

    private data class QueryParam(
        val rawKey: String,
        val rawValue: String?,
        val decodedKey: String
    ) {
        fun toRawPair(): String = if (rawValue == null) rawKey else "$rawKey=$rawValue"
    }

    private data class ParsedHttpUrl(
        val scheme: String,
        val host: String,
        val port: Int?,
        val path: String,
        val rawPath: String,
        val rawQuery: String?,
        val rawFragment: String?
    )

    fun buildAccountPortalUrl(index: Int): String {
        val safeIndex = index.coerceAtLeast(0)
        return "https://$PORTAL_HOST/u/$safeIndex"
    }

    fun extractAccountIndex(url: String?): Int? {
        if (url.isNullOrBlank()) return null
        val trimmed = stripAsciiTabAndNewlines(url).trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("/") || trimmed.startsWith("\\")) {
            val qIdx = trimmed.indexOf('?')
            val fIdx = trimmed.indexOf('#')
            val pathEnd = minPositiveIndex(qIdx, fIdx, trimmed.length)
            val path = canonicalizePath(trimmed.substring(0, pathEnd))
            PATH_INDEX_REGEX.find(path)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { idx ->
                if (idx >= 0) return idx
            }
            val rawQuery = if (qIdx >= 0 && (fIdx < 0 || qIdx < fIdx)) {
                trimmed.substring(qIdx + 1, if (fIdx >= 0) fIdx else trimmed.length)
            } else null
            extractParamIndex(rawQuery)?.let { return it }
            val rawFragment = if (fIdx >= 0) trimmed.substring(fIdx + 1) else null
            return extractParamIndex(rawFragment)
        }

        val parsed = parseHttpUrl(trimmed) ?: return null
        val isPortal = isPortalHost(parsed.host)
        val isAuth = isGoogleAuthHost(parsed.host)
        if (!isPortal && !isAuth) return null

        if (isPortal) {
            PATH_INDEX_REGEX.find(parsed.path)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { idx ->
                if (idx >= 0) return idx
            }
        }
        extractParamIndex(parsed.rawQuery)?.let { return it }
        return extractParamIndex(parsed.rawFragment)
    }

    fun normalizePortalUrl(url: String, lockedIndex: Int): String {
        val parsed = parseHttpUrl(url) ?: return url
        if (!isPortalHost(parsed.host)) return url
        if (parsed.port != null && parsed.port != 80 && parsed.port != 443) return url

        if (isOAuthCallbackFragment(parsed.rawFragment)) {
            val trailingMatch = ACCOUNT_ROOT_TRAILING_SLASH_REGEX.matchEntire(parsed.path)
            val normalizedPath = if (trailingMatch != null) "/u/${trailingMatch.groupValues[1]}" else parsed.path
            return if (normalizedPath != parsed.rawPath || hasAsciiTabOrNewline(url)) {
                buildPortalResultUrl(normalizedPath, parsed.rawQuery, parsed.rawFragment)
            } else {
                url
            }
        }
        if (isSpecialPortalRoute(parsed.path)) {
            return if (parsed.path != parsed.rawPath || hasAsciiTabOrNewline(url)) {
                buildPortalResultUrl(parsed.path, parsed.rawQuery, parsed.rawFragment)
            } else {
                url
            }
        }

        val safeLocked = lockedIndex.coerceAtLeast(0)
        val params = parseQueryParams(parsed.rawQuery)
        val hasAuthUserParam = params.any { it.decodedKey == "authuser" }
        val queryAuthUser = extractAuthUserFromParams(params)

        var newPath = parsed.path
        var stripAllAuthUser = false

        val trailingMatch = ACCOUNT_ROOT_TRAILING_SLASH_REGEX.matchEntire(parsed.path)
        val exactMatch = ACCOUNT_ROOT_EXACT_REGEX.matchEntire(parsed.path)
        val subpathMatch = ACCOUNT_SUBPATH_REGEX.matchEntire(parsed.path)

        when {
            parsed.path.isEmpty() || parsed.path == "/" -> {
                if (safeLocked > 0) {
                    val targetIdx = if (queryAuthUser != null && queryAuthUser > 0) {
                        queryAuthUser
                    } else {
                        safeLocked
                    }
                    newPath = "/u/$targetIdx"
                    if (hasAuthUserParam) {
                        stripAllAuthUser = true
                    }
                } else if (queryAuthUser != null) {
                    newPath = "/u/$queryAuthUser"
                    stripAllAuthUser = true
                }
            }
            trailingMatch != null -> {
                val pathIdx = trailingMatch.groupValues[1].toIntOrNull() ?: 0
                val targetIdx = if (safeLocked > 0 && pathIdx == 0) safeLocked else pathIdx
                newPath = "/u/$targetIdx"
                if (hasAuthUserParam && (targetIdx > 0 || queryAuthUser == targetIdx || safeLocked == 0)) {
                    stripAllAuthUser = true
                }
            }
            exactMatch != null -> {
                val pathIdx = exactMatch.groupValues[1].toIntOrNull() ?: 0
                val targetIdx = if (safeLocked > 0 && pathIdx == 0) safeLocked else pathIdx
                newPath = "/u/$targetIdx"
                if (hasAuthUserParam && (targetIdx > 0 || queryAuthUser == targetIdx || safeLocked == 0)) {
                    stripAllAuthUser = true
                }
            }
            subpathMatch != null -> {
                val pathIdx = subpathMatch.groupValues[1].toIntOrNull() ?: 0
                val subpath = subpathMatch.groupValues[2]
                val targetIdx = if (safeLocked > 0 && pathIdx == 0) safeLocked else pathIdx
                newPath = "/u/$targetIdx/$subpath"
                if (hasAuthUserParam && (targetIdx > 0 || queryAuthUser == targetIdx || safeLocked == 0)) {
                    stripAllAuthUser = true
                }
            }
            else -> {
                val normalizedSubpath = if (parsed.path.startsWith("/")) parsed.path else "/${parsed.path}"
                if (safeLocked > 0) {
                    newPath = "/u/$safeLocked$normalizedSubpath"
                    if (hasAuthUserParam) {
                        stripAllAuthUser = true
                    }
                } else if (queryAuthUser != null && queryAuthUser > 0) {
                    newPath = "/u/$queryAuthUser$normalizedSubpath"
                    stripAllAuthUser = true
                }
            }
        }

        val updatedParams = if (stripAllAuthUser) {
            params.filterNot { it.decodedKey == "authuser" }
        } else {
            params
        }
        val rebuiltQuery = serializeQueryParams(updatedParams, parsed.rawQuery != null && updatedParams.isEmpty() && !stripAllAuthUser)
        return buildPortalResultUrl(newPath, rebuiltQuery, parsed.rawFragment)
    }

    fun rewriteAuthRedirectUrl(url: String, lockedIndex: Int): String {
        return rewriteAuthRedirectUrlInternal(url, lockedIndex, depth = 0)
    }

    private fun rewriteAuthRedirectUrlInternal(url: String, lockedIndex: Int, depth: Int): String {
        if (depth > 3) return url
        val parsed = parseHttpUrl(url) ?: return url
        val isGoogleAuth = isGoogleAuthHost(parsed.host)
        val isPortalAuth = isPortalHost(parsed.host) && isPortalAuthPath(parsed.path)
        if (!isGoogleAuth && !isPortalAuth) return url

        val safeLocked = lockedIndex.coerceAtLeast(0)
        val params = parseQueryParams(parsed.rawQuery)

        // Do not alter unrelated Google sign-in flows (e.g., continue=https://mail.google.com/ or nested chains)
        if (isGoogleAuth && hasForeignContinue(params, depth)) {
            return url
        }

        var changed = false
        var hasAuthUser = false
        val rewrittenParams = mutableListOf<QueryParam>()

        for (param in params) {
            when (param.decodedKey) {
                "authuser" -> {
                    if (safeLocked > 0) {
                        if (!hasAuthUser) {
                            hasAuthUser = true
                            val desired = safeLocked.toString()
                            if (param.rawValue != desired) {
                                changed = true
                            }
                            rewrittenParams.add(QueryParam("authuser", desired, "authuser"))
                        } else {
                            // Drop duplicate authuser params for idempotency
                            changed = true
                        }
                    } else {
                        rewrittenParams.add(param)
                    }
                }
                "continue", "followup" -> {
                    val rawVal = param.rawValue
                    if (rawVal != null) {
                        val decodedVal = safeUrlDecode(rawVal)
                        val targetParsed = parseHttpUrl(decodedVal)
                        val normalizedTarget = when {
                            targetParsed != null && isPortalHost(targetParsed.host) && isPortalAuthPath(targetParsed.path) ->
                                rewriteAuthRedirectUrlInternal(decodedVal, safeLocked, depth + 1)
                            targetParsed != null && isPortalHost(targetParsed.host) ->
                                normalizePortalUrl(decodedVal, safeLocked)
                            targetParsed != null && isGoogleAuthHost(targetParsed.host) ->
                                rewriteAuthRedirectUrlInternal(decodedVal, safeLocked, depth + 1)
                            else -> decodedVal
                        }
                        if (normalizedTarget != decodedVal) {
                            changed = true
                            rewrittenParams.add(
                                QueryParam(param.rawKey, urlEncode(normalizedTarget), param.decodedKey)
                            )
                        } else {
                            rewrittenParams.add(param)
                        }
                    } else {
                        rewrittenParams.add(param)
                    }
                }
                "returnTo" -> {
                    if (isPortalAuth && safeLocked > 0 && param.rawValue != null) {
                        val decodedVal = safeUrlDecode(param.rawValue)
                        val normalizedReturnTo = normalizeReturnToPath(decodedVal, safeLocked, depth + 1)
                        if (normalizedReturnTo != decodedVal) {
                            changed = true
                            rewrittenParams.add(
                                QueryParam(param.rawKey, urlEncode(normalizedReturnTo), param.decodedKey)
                            )
                        } else {
                            rewrittenParams.add(param)
                        }
                    } else {
                        rewrittenParams.add(param)
                    }
                }
                else -> {
                    // Preserve redirect_uri, state, flowName, hl, dsh, etc. byte-for-byte
                    rewrittenParams.add(param)
                }
            }
        }

        if (safeLocked > 0 && !hasAuthUser) {
            changed = true
            rewrittenParams.add(QueryParam("authuser", safeLocked.toString(), "authuser"))
        }

        val pathChanged = isPortalAuth && parsed.path != parsed.rawPath
        if (!changed && !pathChanged && !hasAsciiTabOrNewline(url)) {
            return url
        }

        val schemeOut = if (isPortalAuth) "https" else parsed.scheme
        val authorityOut = buildAuthority(parsed.host, parsed.port)
        val pathOut = if (isPortalAuth) parsed.path else parsed.rawPath
        val queryOut = serializeQueryParams(rewrittenParams, preserveEmptyQuestionMark = false)
        return buildString {
            append(schemeOut).append("://").append(authorityOut)
            append(pathOut)
            if (queryOut != null) append('?').append(queryOut)
            if (parsed.rawFragment != null) append('#').append(parsed.rawFragment)
        }
    }

    @JvmOverloads
    fun evaluateNavigation(
        url: String,
        lockedIndex: Int,
        isRedirect: Boolean,
        pendingAccountSwitch: Boolean = false
    ): NavDecision {
        val parsed = parseHttpUrl(url) ?: return NavDecision.ALLOW
        val safeLocked = lockedIndex.coerceAtLeast(0)

        if (isPortalHost(parsed.host)) {
            val pathIdx = PATH_INDEX_REGEX.find(parsed.path)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (isOAuthCallbackFragment(parsed.rawFragment)) {
                val allFragAuthUsers = extractAllParamIndices(parsed.rawFragment)
                val fragAuthUser = allFragAuthUsers.lastOrNull()
                val hasZeroFragAuth = allFragAuthUsers.any { it == 0 }
                val queryParams = parseQueryParams(parsed.rawQuery)
                val allQueryAuthUsers = extractAllAuthUsers(queryParams)
                val queryAuthUser = allQueryAuthUsers.lastOrNull()
                val hasZeroQueryAuth = allQueryAuthUsers.any { it == 0 }
                val isBlockedZero = !pendingAccountSwitch && safeLocked > 0 &&
                    (fragAuthUser == 0 || hasZeroFragAuth || pathIdx == 0 || queryAuthUser == 0 || hasZeroQueryAuth)
                val isBlockedRedirectMismatch = !pendingAccountSwitch && safeLocked > 0 && isRedirect &&
                    ((pathIdx != null && pathIdx != safeLocked) ||
                        (fragAuthUser != null && fragAuthUser != safeLocked) ||
                        (queryAuthUser != null && queryAuthUser != safeLocked))
                if (isBlockedZero || isBlockedRedirectMismatch) {
                    return NavDecision.REDIRECT(buildAccountPortalUrl(safeLocked))
                }
                val normalized = normalizePortalUrl(url, safeLocked)
                return if (normalized != url) NavDecision.REDIRECT(normalized) else NavDecision.ALLOW
            }

            if (isPortalAuthPath(parsed.path)) {
                if (pendingAccountSwitch || safeLocked <= 0) {
                    return NavDecision.ALLOW
                }
                val rewritten = rewriteAuthRedirectUrl(url, safeLocked)
                return if (rewritten != url) NavDecision.REDIRECT(rewritten) else NavDecision.ALLOW
            }

            if (isSpecialPortalRoute(parsed.path)) {
                return NavDecision.ALLOW
            }

            val params = parseQueryParams(parsed.rawQuery)
            val queryAuthUser = extractAuthUserFromParams(params)
            if ((parsed.path.isEmpty() || parsed.path == "/") && queryAuthUser != null) {
                if (pendingAccountSwitch) {
                    val chosenTarget = normalizePortalUrl(url, queryAuthUser).let { norm ->
                        if (queryAuthUser == 0) {
                            val remainingParams = params.filterNot { it.decodedKey == "authuser" }
                            val q = serializeQueryParams(remainingParams, preserveEmptyQuestionMark = false)
                            buildPortalResultUrl("/u/0", q, parsed.rawFragment)
                        } else {
                            norm
                        }
                    }
                    return if (chosenTarget != url) NavDecision.REDIRECT(chosenTarget) else NavDecision.ALLOW
                }
                if (queryAuthUser > 0) {
                    val target = normalizePortalUrl(url, queryAuthUser)
                    return if (target != url) NavDecision.REDIRECT(target) else NavDecision.ALLOW
                }
            }

            // Forced server redirect to a different account index when locked > 0 must snap back to lockedIndex
            if (!pendingAccountSwitch && safeLocked > 0 && isRedirect && pathIdx != null && pathIdx != safeLocked) {
                val forcedPath = when {
                    ACCOUNT_SUBPATH_REGEX.matchEntire(parsed.path) != null -> {
                        val sub = ACCOUNT_SUBPATH_REGEX.matchEntire(parsed.path)!!.groupValues[2]
                        "/u/$safeLocked/$sub"
                    }
                    else -> "/u/$safeLocked"
                }
                val cleanParams = params.filterNot { it.decodedKey == "authuser" }
                val forcedQuery = serializeQueryParams(cleanParams, parsed.rawQuery != null && cleanParams.isEmpty() && params.isEmpty())
                val forcedUrl = buildPortalResultUrl(forcedPath, forcedQuery, parsed.rawFragment)
                return if (forcedUrl != url) NavDecision.REDIRECT(forcedUrl) else NavDecision.ALLOW
            }

            // Intentional switch (e.g. /u/3 when lockedIndex = 2, or /u/0 during pendingAccountSwitch)
            if (pathIdx != null && pathIdx != safeLocked && ((pathIdx > 0 && !isRedirect) || pendingAccountSwitch)) {
                val target = normalizePortalUrl(url, pathIdx)
                return if (target != url) NavDecision.REDIRECT(target) else NavDecision.ALLOW
            }

            val normalized = normalizePortalUrl(url, safeLocked)
            return if (normalized != url) NavDecision.REDIRECT(normalized) else NavDecision.ALLOW
        }

        if (isGoogleAuthHost(parsed.host)) {
            if (pendingAccountSwitch || safeLocked <= 0) {
                return NavDecision.ALLOW
            }
            val pathLower = parsed.path.lowercase()
            val isAutoRewriteAuthPath = isRedirect ||
                pathLower.startsWith("/servicelogin") ||
                pathLower.startsWith("/v3/signin") ||
                pathLower.startsWith("/checkcookie") ||
                pathLower.startsWith("/o/oauth2/") ||
                pathLower.startsWith("/interactivelogin") ||
                pathLower.startsWith("/accountchooser")
            if (isAutoRewriteAuthPath) {
                val rewritten = rewriteAuthRedirectUrl(url, safeLocked)
                if (rewritten != url) {
                    return NavDecision.REDIRECT(rewritten)
                }
            }
            return NavDecision.ALLOW
        }

        return NavDecision.ALLOW
    }

    fun sanitizeRestoredUrl(url: String?, lockedIndex: Int): String {
        val safeLocked = lockedIndex.coerceAtLeast(0)
        val fallback = buildAccountPortalUrl(safeLocked)
        if (url.isNullOrBlank()) return fallback

        val parsed = parseHttpUrl(url) ?: return fallback
        if (isLocalOrPrivateEndpoint(parsed.host, parsed.port)) return fallback
        if (!isPortalHost(parsed.host)) return fallback
        if (parsed.port != null && parsed.port != 80 && parsed.port != 443) return fallback

        if (isOAuthCallbackFragment(parsed.rawFragment)) return fallback
        if (isPortalAuthPath(parsed.path) || isSpecialPortalRoute(parsed.path)) return fallback

        if (parsed.path.isEmpty() || parsed.path == "/") {
            return fallback
        }

        val pathIdx = PATH_INDEX_REGEX.find(parsed.path)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (safeLocked > 0) {
            if (pathIdx == null || pathIdx == 0) {
                return fallback
            }
        }

        return normalizePortalUrl(url, safeLocked)
    }

    fun buildSessionLockJs(lockedIndex: Int): String {
        val safeLocked = lockedIndex.coerceAtLeast(0)
        return """
(function() {
    try {
        var h = window.location && window.location.hostname ? String(window.location.hostname).toLowerCase() : '';
        if (h !== '$PORTAL_HOST') return;
        var idx = $safeLocked;
        window.__agyLockedSessionIndex = idx;
        var storageKey = '$SESSION_STORAGE_KEY';
        if (!(idx > 0)) {
            try {
                if (window.sessionStorage) {
                    window.sessionStorage.setItem(storageKey, '0');
                }
            } catch (e) {}
            return;
        }
        var idxStr = String(idx);
        try {
            if (window.sessionStorage) {
                window.sessionStorage.setItem(storageKey, idxStr);
                window.sessionStorage.removeItem('agy.oauth.prefix_reload');
            }
        } catch (e) {}
        if (!window.__agyStorageLockInstalled && window.Storage && window.Storage.prototype) {
            window.__agyStorageLockInstalled = true;
            var origSetItem = window.Storage.prototype.setItem;
            window.Storage.prototype.setItem = function(key, value) {
                try {
                    if (this === window.sessionStorage && key === storageKey && window.__agyLockedSessionIndex > 0) {
                        return origSetItem.call(this, key, String(window.__agyLockedSessionIndex));
                    }
                } catch (e) {}
                return origSetItem.apply(this, arguments);
            };
        }
        function canonicalizePath(rawPath) {
            if (!rawPath) return '/';
            var normalizedInput = String(rawPath).replace(/[\t\n\r]/g, '').replace(/\\/g, '/').replace(/%2e/gi, '.');
            var collapsed = normalizedInput.replace(/\/+/g, '/');
            if (collapsed.charAt(0) !== '/') collapsed = '/' + collapsed;
            var hadTrailing = collapsed.length > 1 && (
                collapsed.slice(-1) === '/' ||
                collapsed.slice(-2) === '/.' ||
                collapsed.slice(-3) === '/..'
            );
            var parts = collapsed.split('/');
            var segs = [];
            for (var i = 0; i < parts.length; i++) {
                var seg = parts[i];
                if (!seg || seg === '.') continue;
                if (seg === '..') {
                    if (segs.length > 0) segs.pop();
                } else {
                    segs.push(seg);
                }
            }
            var res = segs.length === 0 ? '/' : ('/' + segs.join('/') + (hadTrailing ? '/' : ''));
            var uMatch = /^\/[uU]\/(\d+)(\/.*)?${'$'}/.exec(res);
            if (uMatch) {
                res = '/u/' + uMatch[1] + (uMatch[2] || '');
            } else {
                var lower = res.toLowerCase();
                var prefixes = ['/oauth', '/continue', '/signin', '/__agy_local', '/environments', '/r', '/remote', '/_', '/favicon.ico', '/robots.txt', '/manifest.json'];
                for (var j = 0; j < prefixes.length; j++) {
                    var pf = prefixes[j];
                    if (lower === pf || lower.indexOf(pf + '/') === 0) {
                        res = pf + res.substring(pf.length);
                        break;
                    }
                }
            }
            return res;
        }
        function isReservedPath(p) {
            return p === '/oauth' || p.indexOf('/oauth/') === 0 ||
                p === '/continue' || p.indexOf('/continue/') === 0 ||
                p.indexOf('/_/') === 0 ||
                p === '/signin' || p.indexOf('/signin/') === 0 ||
                p === '/__agy_local' || p.indexOf('/__agy_local/') === 0 ||
                p === '/environments' || p.indexOf('/environments/') === 0 ||
                p === '/r' || p.indexOf('/r/') === 0 ||
                p === '/remote' || p.indexOf('/remote/') === 0 ||
                p === '/favicon.ico' || p === '/robots.txt' || p === '/manifest.json';
        }
        function isOAuthHash(hVal) {
            return !!hVal && /(?:^#|&)access_token=|(?:^#|&)id_token=|(?:^#|&)error=/.test(hVal);
        }
        function rewritePathIfNeeded(rawPath, targetIdxStr) {
            var p = canonicalizePath(rawPath);
            if (isReservedPath(p)) return null;
            var prefix = '/u/' + targetIdxStr;
            if (p === '/' || p === '' || /^\/u\/0+\/?${'$'}/.test(p)) {
                return prefix;
            }
            var u0Sub = /^\/u\/0+\/(.+)${'$'}/.exec(p);
            if (u0Sub) {
                return prefix + '/' + u0Sub[1];
            }
            var rootTrailing = /^\/u\/(\d+)\/${'$'}/.exec(p);
            if (rootTrailing) {
                return '/u/' + rootTrailing[1];
            }
            if (!/^\/u\/\d+(?:\/|${'$'})/.test(p)) {
                return prefix + (p.charAt(0) === '/' ? p : '/' + p);
            }
            if (p !== rawPath) {
                return p;
            }
            return null;
        }
        function rewriteHistoryUrl(rawUrl) {
            if (rawUrl === null || rawUrl === undefined || rawUrl === '') return rawUrl;
            var curIdx = window.__agyLockedSessionIndex;
            if (!(curIdx > 0)) return rawUrl;
            try {
                var rawStr = String(rawUrl);
                var parsed = new URL(rawStr, window.location.href);
                if (parsed.origin !== window.location.origin) return rawUrl;
                if (isOAuthHash(parsed.hash)) return rawUrl;
                var candidatePath = parsed.pathname || '/';
                var nextPath = rewritePathIfNeeded(candidatePath, String(curIdx));
                if (nextPath !== null) {
                    parsed.pathname = nextPath;
                    return parsed.pathname + parsed.search + parsed.hash;
                }
                return rawUrl;
            } catch (e) {
                return rawUrl;
            }
        }
        if (!window.__agyHistoryLockInstalled && window.history) {
            var installHistoryPatch = function(target) {
                if (!target) return false;
                var origPush = target.pushState;
                var origReplace = target.replaceState;
                var pushOk = typeof origPush !== 'function';
                var replaceOk = typeof origReplace !== 'function';
                if (typeof origPush === 'function') {
                    var wrappedPush = function(state, title, url) {
                        if (this === window.history && arguments.length >= 3 && url !== null && url !== undefined) {
                            return origPush.call(this, state, title, rewriteHistoryUrl(url));
                        }
                        return origPush.apply(this, arguments);
                    };
                    try {
                        target.pushState = wrappedPush;
                        if (target.pushState !== wrappedPush && typeof Object.defineProperty === 'function') {
                            Object.defineProperty(target, 'pushState', {
                                value: wrappedPush,
                                configurable: true,
                                writable: true
                            });
                        }
                        pushOk = (target.pushState === wrappedPush);
                    } catch (e) {
                        pushOk = false;
                    }
                }
                if (typeof origReplace === 'function') {
                    var wrappedReplace = function(state, title, url) {
                        if (this === window.history && arguments.length >= 3 && url !== null && url !== undefined) {
                            return origReplace.call(this, state, title, rewriteHistoryUrl(url));
                        }
                        return origReplace.apply(this, arguments);
                    };
                    try {
                        target.replaceState = wrappedReplace;
                        if (target.replaceState !== wrappedReplace && typeof Object.defineProperty === 'function') {
                            Object.defineProperty(target, 'replaceState', {
                                value: wrappedReplace,
                                configurable: true,
                                writable: true
                            });
                        }
                        replaceOk = (target.replaceState === wrappedReplace);
                    } catch (e) {
                        replaceOk = false;
                    }
                    if (replaceOk && !window.__agyOrigReplaceState) {
                        window.__agyOrigReplaceState = origReplace;
                    }
                }
                return pushOk && replaceOk && (typeof origPush === 'function' || typeof origReplace === 'function');
            };
            var hasOwnPush = typeof window.history.pushState === 'function' && Object.prototype.hasOwnProperty.call(window.history, 'pushState');
            var hasOwnReplace = typeof window.history.replaceState === 'function' && Object.prototype.hasOwnProperty.call(window.history, 'replaceState');
            var patched = false;
            if (!hasOwnPush && !hasOwnReplace && window.History && window.History.prototype) {
                patched = installHistoryPatch(window.History.prototype);
            }
            if (!patched) {
                patched = installHistoryPatch(window.history);
            }
            if (patched) {
                window.__agyHistoryLockInstalled = true;
            }
        }
        var curPath = window.location.pathname || '/';
        var curHash = window.location.hash || '';
        if (!isOAuthHash(curHash)) {
            var nextPath = rewritePathIfNeeded(curPath, idxStr);
            if (nextPath !== null) {
                var repaired = nextPath + window.location.search + curHash;
                var fn = window.__agyOrigReplaceState || window.history.replaceState;
                if (typeof fn === 'function') {
                    fn.call(window.history, window.history.state, '', repaired);
                }
            }
        }
    } catch (e) {}
})();
        """.trimIndent()
    }

    fun isTrailingSlashSelfRedirect(incomingUrl: String, currentWebViewUrl: String?): Boolean {
        if (currentWebViewUrl.isNullOrBlank()) return false
        val incoming = parseHttpUrl(incomingUrl) ?: return false
        val current = parseHttpUrl(currentWebViewUrl) ?: return false

        if (!isPortalHost(incoming.host) || !isPortalHost(current.host)) return false
        if (!incoming.scheme.equals(current.scheme, ignoreCase = true)) return false
        val incomingPort = incoming.port ?: if (incoming.scheme.equals("http", ignoreCase = true)) 80 else 443
        val currentPort = current.port ?: if (current.scheme.equals("http", ignoreCase = true)) 80 else 443
        if (incomingPort != currentPort) return false

        val incomingMatch = ACCOUNT_ROOT_TRAILING_SLASH_REGEX.matchEntire(incoming.path) ?: return false
        val currentMatch = ACCOUNT_ROOT_EXACT_REGEX.matchEntire(current.path) ?: return false

        if (incomingMatch.groupValues[1] != currentMatch.groupValues[1]) return false
        if ((incoming.rawQuery ?: "") != (current.rawQuery ?: "")) return false
        if ((incoming.rawFragment ?: "") != (current.rawFragment ?: "")) return false

        return true
    }

    private fun hasForeignContinue(params: List<QueryParam>, depth: Int): Boolean {
        if (depth > 5) return false
        return params.any { param ->
            if (param.decodedKey != "continue" && param.decodedKey != "followup") {
                false
            } else {
                val decodedTarget = safeUrlDecode(param.rawValue.orEmpty())
                val targetParsed = parseHttpUrl(decodedTarget)
                when {
                    targetParsed == null -> false
                    isPortalHost(targetParsed.host) -> false
                    isGoogleAuthHost(targetParsed.host) -> {
                        hasForeignContinue(parseQueryParams(targetParsed.rawQuery), depth + 1)
                    }
                    else -> true
                }
            }
        }
    }

    private fun canonicalizePath(rawPath: String): String {
        if (rawPath.isEmpty()) return "/"
        val normalized = rawPath.replace('\\', '/').replace("%2e", ".", ignoreCase = true)
        val sb = StringBuilder(normalized.length)
        var prevSlash = false
        for (ch in normalized) {
            if (ch == '/') {
                if (!prevSlash) {
                    sb.append(ch)
                    prevSlash = true
                }
            } else {
                sb.append(ch)
                prevSlash = false
            }
        }
        var collapsed = sb.toString()
        if (!collapsed.startsWith("/")) {
            collapsed = "/$collapsed"
        }

        val hadTrailingSlash = collapsed.length > 1 && (
            collapsed.endsWith("/") ||
                collapsed.endsWith("/.") ||
                collapsed.endsWith("/..")
            )
        val segments = mutableListOf<String>()
        for (seg in collapsed.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
                else -> segments.add(seg)
            }
        }
        val resolved = if (segments.isEmpty()) {
            "/"
        } else {
            buildString {
                for (seg in segments) {
                    append('/').append(seg)
                }
                if (hadTrailingSlash) append('/')
            }
        }
        return canonicalizePortalPrefixes(resolved)
    }

    private fun canonicalizePortalPrefixes(path: String): String {
        val accountMatch = ACCOUNT_PREFIX_CASE_REGEX.matchEntire(path)
        if (accountMatch != null) {
            return "/u/${accountMatch.groupValues[1]}${accountMatch.groupValues[2]}"
        }
        val lower = path.lowercase()
        for (prefix in SPECIAL_CASE_PREFIXES) {
            if (lower == prefix || lower.startsWith("$prefix/")) {
                return prefix + path.substring(prefix.length)
            }
        }
        return path
    }

    private fun isPortalHost(host: String): Boolean {
        return host.equals(PORTAL_HOST, ignoreCase = true)
    }

    private fun isGoogleAuthHost(host: String): Boolean {
        return host.equals(ACCOUNTS_HOST, ignoreCase = true) ||
            host.equals(YOUTUBE_ACCOUNTS_HOST, ignoreCase = true)
    }

    private fun isPortalAuthPath(path: String): Boolean {
        val lower = path.lowercase()
        return lower == "/oauth" || lower.startsWith("/oauth/") ||
            lower == "/continue" || lower.startsWith("/continue/") ||
            lower == "/signin" || lower.startsWith("/signin/")
    }

    private fun isSpecialPortalRoute(path: String): Boolean {
        val lower = path.lowercase()
        return isPortalAuthPath(lower) ||
            lower.startsWith("/_/") ||
            lower == "/__agy_local" || lower.startsWith("/__agy_local/") ||
            lower == "/environments" || lower.startsWith("/environments/") ||
            lower == "/r" || lower.startsWith("/r/") ||
            lower == "/remote" || lower.startsWith("/remote/") ||
            lower == "/favicon.ico" ||
            lower == "/robots.txt" ||
            lower == "/manifest.json"
    }

    private fun isOAuthCallbackFragment(rawFragment: String?): Boolean {
        if (rawFragment.isNullOrEmpty()) return false
        return rawFragment.split('&').any { part ->
            val key = part.substringBefore('=')
            key == "access_token" || key == "id_token" || key == "error"
        }
    }

    private fun isLocalOrPrivateEndpoint(host: String, port: Int?): Boolean {
        if (port == BRIDGE_PORT) return true
        val lower = host.lowercase()
        if (lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower == "[::1]" || lower == "0.0.0.0") {
            return true
        }
        val match = IPV4_REGEX.matchEntire(lower) ?: return false
        val octets = (1..4).map { match.groupValues[it].toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return a == 10 ||
            a == 127 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }

    private fun parseHttpUrl(rawUrl: String): ParsedHttpUrl? {
        val trimmed = stripAsciiTabAndNewlines(rawUrl).trim()
        if (trimmed.isEmpty()) return null
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return null

        val scheme = trimmed.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https") return null

        val rest = trimmed.substring(schemeEnd + 3)
        if (rest.isEmpty()) return null

        val authEnd = minPositiveIndex(
            rest.indexOf('/'),
            rest.indexOf('\\'),
            rest.indexOf('?'),
            rest.indexOf('#'),
            rest.length
        )
        val authority = rest.substring(0, authEnd)
        if (authority.isEmpty()) return null

        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) return null

        val (host, port) = parseHostAndPort(hostPort) ?: return null

        val tail = rest.substring(authEnd)
        val hashIdx = tail.indexOf('#')
        val pathAndQuery = if (hashIdx >= 0) tail.substring(0, hashIdx) else tail
        val rawFragment = if (hashIdx >= 0) tail.substring(hashIdx + 1) else null

        val queryIdx = pathAndQuery.indexOf('?')
        val rawPath = if (queryIdx >= 0) pathAndQuery.substring(0, queryIdx) else pathAndQuery
        val path = canonicalizePath(rawPath)
        val rawQuery = if (queryIdx >= 0) pathAndQuery.substring(queryIdx + 1) else null

        return ParsedHttpUrl(
            scheme = scheme,
            host = host,
            port = port,
            path = path,
            rawPath = rawPath,
            rawQuery = rawQuery,
            rawFragment = rawFragment
        )
    }

    private fun parseHostAndPort(hostPort: String): Pair<String, Int?>? {
        if (hostPort.any { it.isWhitespace() || it == '\\' }) return null
        if (hostPort.startsWith("[")) {
            val closeIdx = hostPort.indexOf(']')
            if (closeIdx <= 1) return null
            val host = hostPort.substring(0, closeIdx + 1)
            val after = hostPort.substring(closeIdx + 1)
            if (after.isEmpty()) return host to null
            if (!after.startsWith(":")) return null
            val port = after.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return host to port
        }

        if (hostPort.contains('[') || hostPort.contains(']')) return null
        val colonIdx = hostPort.indexOf(':')
        if (colonIdx < 0) {
            return hostPort to null
        }
        // Multiple colons outside [...] is malformed
        if (hostPort.indexOf(':', colonIdx + 1) >= 0) return null
        val host = hostPort.substring(0, colonIdx)
        if (host.isEmpty()) return null
        val portStr = hostPort.substring(colonIdx + 1)
        if (portStr.isEmpty()) return null
        val port = portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return host to port
    }

    private fun parseQueryParams(rawQuery: String?): List<QueryParam> {
        if (rawQuery.isNullOrEmpty()) return emptyList()
        return rawQuery.split('&').filter { it.isNotEmpty() }.map { segment ->
            val eqIdx = segment.indexOf('=')
            if (eqIdx < 0) {
                QueryParam(segment, null, safeUrlDecode(segment))
            } else {
                val k = segment.substring(0, eqIdx)
                val v = segment.substring(eqIdx + 1)
                QueryParam(k, v, safeUrlDecode(k))
            }
        }
    }

    private fun serializeQueryParams(
        params: List<QueryParam>,
        preserveEmptyQuestionMark: Boolean
    ): String? {
        if (params.isEmpty()) {
            return if (preserveEmptyQuestionMark) "" else null
        }
        return params.joinToString("&") { it.toRawPair() }
    }

    private fun extractAllAuthUsers(params: List<QueryParam>): List<Int> {
        return params.mapNotNull { param ->
            if (param.decodedKey == "authuser") {
                param.rawValue?.let { safeUrlDecode(it).trim().toIntOrNull() }?.takeIf { it >= 0 }
            } else {
                null
            }
        }
    }

    private fun extractAuthUserFromParams(params: List<QueryParam>): Int? {
        return extractAllAuthUsers(params).lastOrNull()
    }

    private fun extractAllParamIndices(rawParams: String?): List<Int> {
        if (rawParams.isNullOrEmpty()) return emptyList()
        val results = mutableListOf<Int>()
        for (segment in rawParams.split('&')) {
            val eqIdx = segment.indexOf('=')
            if (eqIdx <= 0) continue
            val key = safeUrlDecode(segment.substring(0, eqIdx))
            if (key == "authuser") {
                val value = safeUrlDecode(segment.substring(eqIdx + 1)).trim().toIntOrNull()
                if (value != null && value >= 0) {
                    results.add(value)
                }
            }
        }
        return results
    }

    private fun extractParamIndex(rawParams: String?): Int? {
        return extractAllParamIndices(rawParams).lastOrNull()
    }

    private fun normalizeReturnToPath(returnTo: String, safeLocked: Int, depth: Int = 0): String {
        if (depth > 3) return returnTo
        val cleaned = stripAsciiTabAndNewlines(returnTo).trim()
        if (cleaned.startsWith("http://", ignoreCase = true) ||
            cleaned.startsWith("https://", ignoreCase = true)
        ) {
            val parsed = parseHttpUrl(cleaned)
            return if (parsed != null && isPortalHost(parsed.host) && isPortalAuthPath(parsed.path)) {
                rewriteAuthRedirectUrlInternal(cleaned, safeLocked, depth + 1)
            } else {
                normalizePortalUrl(cleaned, safeLocked)
            }
        }
        if (cleaned.startsWith("//") && !cleaned.startsWith("///")) {
            val protoCandidate = "https:$cleaned"
            val parsed = parseHttpUrl(protoCandidate)
            if (parsed != null && isPortalHost(parsed.host) &&
                (parsed.port == null || parsed.port == 80 || parsed.port == 443)
            ) {
                val normalizedUrl = if (isPortalAuthPath(parsed.path)) {
                    rewriteAuthRedirectUrlInternal(protoCandidate, safeLocked, depth + 1)
                } else {
                    normalizePortalUrl(protoCandidate, safeLocked)
                }
                val normParsed = parseHttpUrl(normalizedUrl)
                if (normParsed != null && isPortalHost(normParsed.host)) {
                    return buildString {
                        append(normParsed.path)
                        if (normParsed.rawQuery != null) append('?').append(normParsed.rawQuery)
                        if (normParsed.rawFragment != null) append('#').append(normParsed.rawFragment)
                    }
                }
            }
            return returnTo
        }
        if (cleaned.isEmpty()) {
            return "/u/$safeLocked"
        }
        if (!cleaned.startsWith("/") && !cleaned.startsWith("\\")) {
            return returnTo
        }
        val hashIdx = cleaned.indexOf('#')
        val pathAndQuery = if (hashIdx >= 0) cleaned.substring(0, hashIdx) else cleaned
        val rawFragment = if (hashIdx >= 0) cleaned.substring(hashIdx + 1) else null
        val queryIdx = pathAndQuery.indexOf('?')
        val rawPath = if (queryIdx >= 0) pathAndQuery.substring(0, queryIdx) else pathAndQuery
        val rawQuery = if (queryIdx >= 0) pathAndQuery.substring(queryIdx + 1) else null

        val canon = canonicalizePath(rawPath)
        if (isPortalAuthPath(canon)) {
            val candidateUrl = buildPortalResultUrl(canon, rawQuery, rawFragment)
            val rewrittenUrl = rewriteAuthRedirectUrlInternal(candidateUrl, safeLocked, depth + 1)
            val rewrittenParsed = parseHttpUrl(rewrittenUrl)
            if (rewrittenParsed != null) {
                return buildString {
                    append(rewrittenParsed.path)
                    if (rewrittenParsed.rawQuery != null) append('?').append(rewrittenParsed.rawQuery)
                    if (rewrittenParsed.rawFragment != null) append('#').append(rewrittenParsed.rawFragment)
                }
            }
        }
        val trailingMatch = ACCOUNT_ROOT_TRAILING_SLASH_REGEX.matchEntire(canon)
        val exactMatch = ACCOUNT_ROOT_EXACT_REGEX.matchEntire(canon)
        val subpathMatch = ACCOUNT_SUBPATH_REGEX.matchEntire(canon)
        val normalizedPath = when {
            canon == "/" -> "/u/$safeLocked"
            trailingMatch != null -> {
                val pathIdx = trailingMatch.groupValues[1].toIntOrNull() ?: 0
                val targetIdx = if (safeLocked > 0 && pathIdx == 0) safeLocked else pathIdx
                "/u/$targetIdx"
            }
            exactMatch != null -> {
                val pathIdx = exactMatch.groupValues[1].toIntOrNull() ?: 0
                val targetIdx = if (safeLocked > 0 && pathIdx == 0) safeLocked else pathIdx
                "/u/$targetIdx"
            }
            subpathMatch != null -> {
                val pathIdx = subpathMatch.groupValues[1].toIntOrNull() ?: 0
                val subpath = subpathMatch.groupValues[2]
                val targetIdx = if (safeLocked > 0 && pathIdx == 0) safeLocked else pathIdx
                "/u/$targetIdx/$subpath"
            }
            else -> canon
        }
        val params = parseQueryParams(rawQuery)
        val strippedParams = if (safeLocked > 0 && params.any { it.decodedKey == "authuser" }) {
            params.filterNot { it.decodedKey == "authuser" }
        } else {
            params
        }
        val rebuiltQuery = serializeQueryParams(
            strippedParams,
            preserveEmptyQuestionMark = rawQuery != null && strippedParams.isEmpty() && strippedParams.size == params.size
        )
        return buildString {
            append(normalizedPath)
            if (rebuiltQuery != null) append('?').append(rebuiltQuery)
            if (rawFragment != null) append('#').append(rawFragment)
        }
    }

    private fun hasAsciiTabOrNewline(input: String): Boolean {
        return input.indexOf('\t') >= 0 || input.indexOf('\n') >= 0 || input.indexOf('\r') >= 0
    }

    private fun stripAsciiTabAndNewlines(input: String): String {
        if (!hasAsciiTabOrNewline(input)) return input
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (ch != '\t' && ch != '\n' && ch != '\r') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun buildAuthority(host: String, port: Int?): String {
        return if (port == null) host else "$host:$port"
    }

    private fun buildPortalResultUrl(
        path: String,
        query: String?,
        rawFragment: String?
    ): String {
        return buildString {
            append("https://").append(PORTAL_HOST)
            append(path)
            if (query != null) append('?').append(query)
            if (rawFragment != null) append('#').append(rawFragment)
        }
    }

    private fun safeUrlDecode(value: String): String {
        return try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            value
        }
    }

    private fun urlEncode(value: String): String {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name())
    }

    private fun minPositiveIndex(vararg indices: Int): Int {
        var best = Int.MAX_VALUE
        for (idx in indices) {
            if (idx in 0 until best) {
                best = idx
            }
        }
        return best
    }
}
