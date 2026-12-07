package com.example.antigravity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class AccountSessionGuardTest {

    // --- Group 1: buildAccountPortalUrl (F11) ---

    @Test
    fun buildAccountPortalUrl_zero_hasNoTrailingSlash() {
        val url = AccountSessionGuard.buildAccountPortalUrl(0)
        assertEquals("https://antigravity.google.com/u/0/", url)
        assertTrue(url.endsWith("/"))
    }

    @Test
    fun buildAccountPortalUrl_positiveIndices_haveNoTrailingSlash() {
        assertEquals("https://antigravity.google.com/u/1/", AccountSessionGuard.buildAccountPortalUrl(1))
        assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.buildAccountPortalUrl(2))
        assertEquals("https://antigravity.google.com/u/10/", AccountSessionGuard.buildAccountPortalUrl(10))
    }

    @Test
    fun buildAccountPortalUrl_negativeIndex_clampsToZero() {
        assertEquals("https://antigravity.google.com/u/0/", AccountSessionGuard.buildAccountPortalUrl(-1))
        assertEquals("https://antigravity.google.com/u/0/", AccountSessionGuard.buildAccountPortalUrl(-99))
    }

    // --- Group 2: extractAccountIndex ---

    @Test
    fun extractAccountIndex_matchesPathWithAndWithoutTrailingSlash() {
        assertEquals(2, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/u/2/"))
        assertEquals(2, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/u/2/"))
        assertEquals(10, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/u/10/workspace/abc"))
        assertEquals(3, AccountSessionGuard.extractAccountIndex("/u/3/settings"))
    }

    @Test
    fun extractAccountIndex_matchesQueryAuthuser() {
        assertEquals(3, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/?authuser=3"))
        assertEquals(4, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/?hl=en&authuser=4"))
        assertEquals(2, AccountSessionGuard.extractAccountIndex("https://accounts.google.com/ServiceLogin?authuser=2"))
    }

    @Test
    fun extractAccountIndex_matchesOAuthFragmentAuthuser() {
        assertEquals(
            2,
            AccountSessionGuard.extractAccountIndex(
                "https://antigravity.google.com/#access_token=abc&authuser=2&state=/u/2"
            )
        )
    }

    @Test
    fun extractAccountIndex_ignoresNestedContinueParamAndUnknownHosts() {
        assertNull(
            AccountSessionGuard.extractAccountIndex(
                "https://accounts.google.com/AccountChooser?continue=https%3A%2F%2Fantigravity.google.com%2Fu%2F0"
            )
        )
        assertNull(AccountSessionGuard.extractAccountIndex("https://evil.com/u/5"))
        assertNull(AccountSessionGuard.extractAccountIndex("https://antigravity.google.com@evil.com/u/5"))
    }

    @Test
    fun extractAccountIndex_nullOrBlank_returnsNull() {
        assertNull(AccountSessionGuard.extractAccountIndex(null))
        assertNull(AccountSessionGuard.extractAccountIndex(""))
        assertNull(AccountSessionGuard.extractAccountIndex("   "))
    }

    // --- Group 3: normalizePortalUrl (F11, F12) ---

    @Test
    fun normalizePortalUrl_stripsTrailingSlashOnAccountRoot() {
        assertEquals(
            "https://antigravity.google.com/u/1/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/1/", 1)
        )
        assertEquals(
            "https://antigravity.google.com/u/0/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/0/", 0)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("http://ANTIGRAVITY.GOOGLE.COM/u/2/", 2)
        )
    }

    @Test
    fun normalizePortalUrl_stripsTrailingSlashPreservingQueryAndFragment() {
        assertEquals(
            "https://antigravity.google.com/u/1/?a=1#h",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/1/?a=1#h", 1)
        )
        assertEquals(
            "https://antigravity.google.com/u/1/?hl=en",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/1/?authuser=1&hl=en", 1)
        )
    }

    @Test
    fun normalizePortalUrl_preservesSubpathsAndDeepRoutes() {
        assertEquals(
            "https://antigravity.google.com/u/1/settings/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/1/settings/", 1)
        )
        assertEquals(
            "https://antigravity.google.com/u/1/workspace/abc",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/1/workspace/abc", 1)
        )
        assertEquals(
            "https://antigravity.google.com/u/1/chat?foo=bar#msg",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/1/chat?foo=bar#msg", 1)
        )
    }

    @Test
    fun normalizePortalUrl_bareRootRewritesToLockedIndexWhenPositive() {
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/?authuser=0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/?hl=zh-CN",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/?authuser=0&hl=zh-CN", 2)
        )
    }

    @Test
    fun normalizePortalUrl_whenLockedZero_onlyRewritesRootWithAuthuser() {
        assertEquals(
            "https://antigravity.google.com/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/", 0)
        )
        assertEquals(
            "https://antigravity.google.com/u/3/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/?authuser=3", 0)
        )
        assertEquals(
            "https://antigravity.google.com/u/0/?hl=en",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/?authuser=0&hl=en", 0)
        )
    }

    @Test
    fun normalizePortalUrl_u0AndU0SubpathRewriteToLockedIndexWhenPositive() {
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/0/", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/settings?k=v",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/0/settings?k=v", 2)
        )
    }

    @Test
    fun normalizePortalUrl_preservesDifferentNonZeroAccountAndExplicitAuthuser() {
        assertEquals(
            "https://antigravity.google.com/u/3/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/3/", 1)
        )
        assertEquals(
            "https://antigravity.google.com/u/3/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/?authuser=3", 1)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/workspace/abc",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/workspace/abc", 2)
        )
    }

    @Test
    fun normalizePortalUrl_preservesSpecialRoutesAndOAuthFragments() {
        val specialUrls = listOf(
            "https://antigravity.google.com/__agy_local/api/conversations?limit=50",
            "https://antigravity.google.com/oauth/start?hl=en",
            "https://antigravity.google.com/continue?next=/",
            "https://antigravity.google.com/_/GoogleAntigravity/data",
            "https://antigravity.google.com/signin/v2",
            "https://antigravity.google.com/environments",
            "https://antigravity.google.com/r/1234-5678",
            "https://antigravity.google.com/remote/session",
            "https://antigravity.google.com/#access_token=tok&authuser=2&state=/u/2",
            "https://antigravity.google.com/#error=access_denied&state=abc"
        )
        for (url in specialUrls) {
            assertEquals("Expected unchanged: $url", url, AccountSessionGuard.normalizePortalUrl(url, 2))
        }
    }

    @Test
    fun normalizePortalUrl_leavesNonPortalAndMalformedUrlsUntouched() {
        val untouched = listOf(
            "https://accounts.google.com/ServiceLogin",
            "https://www.google.com/search?q=a",
            "https://antigravity.google.com.evil.com/u/0",
            "https://antigravity.google.com@evil.com/u/0",
            "about:blank",
            "not a url %%",
            "http://[bad"
        )
        for (url in untouched) {
            assertEquals(url, AccountSessionGuard.normalizePortalUrl(url, 2))
        }
    }

    @Test
    fun normalizePortalUrl_isIdempotent() {
        val samples = listOf(
            "https://antigravity.google.com",
            "https://antigravity.google.com/",
            "https://antigravity.google.com/u/1/",
            "https://antigravity.google.com/u/0/workspace/abc?x=1#f",
            "https://antigravity.google.com/?authuser=0&hl=zh-CN",
            "https://antigravity.google.com/u/2?authuser=2",
            "https://antigravity.google.com/environments",
            "https://antigravity.google.com/#access_token=tok&authuser=2"
        )
        for (locked in listOf(-1, 0, 1, 2)) {
            for (url in samples) {
                val once = AccountSessionGuard.normalizePortalUrl(url, locked)
                val twice = AccountSessionGuard.normalizePortalUrl(once, locked)
                assertEquals("Idempotency failed for $url (locked=$locked)", once, twice)
            }
        }
    }

    // --- Group 4: rewriteAuthRedirectUrl (F12) ---

    @Test
    fun rewriteAuthRedirectUrl_accountChooserSetsAuthuserAndNormalizesContinueWithoutTrailingSlash() {
        val input = "https://accounts.google.com/AccountChooser?continue=https%3A%2F%2Fantigravity.google.com%2F"
        val rewritten = AccountSessionGuard.rewriteAuthRedirectUrl(input, 2)
        val params = decodeQueryMap(rewritten)
        assertEquals("2", params["authuser"])
        assertEquals("https://antigravity.google.com/u/2/", params["continue"])
    }

    @Test
    fun rewriteAuthRedirectUrl_serviceLoginOverwritesAuthuser0AndRewritesContinueAndFollowup() {
        val input =
            "https://accounts.google.com/ServiceLogin?passive=1209600" +
                "&continue=https%3A%2F%2Fantigravity.google.com%2Fu%2F0" +
                "&followup=https%3A%2F%2Fantigravity.google.com%2F" +
                "&authuser=0"
        val rewritten = AccountSessionGuard.rewriteAuthRedirectUrl(input, 3)
        val params = decodeQueryMap(rewritten)
        assertEquals("1209600", params["passive"])
        assertEquals("3", params["authuser"])
        assertEquals("https://antigravity.google.com/u/3/", params["continue"])
        assertEquals("https://antigravity.google.com/u/3/", params["followup"])
    }

    @Test
    fun rewriteAuthRedirectUrl_v3SigninPreservesUnrelatedAndUnescapedQueryParams() {
        val input =
            "https://accounts.google.com/v3/signin/identifier?" +
                "continue=https%3A%2F%2Fantigravity.google.com%2Fu%2F1%2Fworkspace%2Fabc" +
                "&flowName=GlifWebSignIn&hl=zh-CN&dsh=S-123|456&ifkv={abc}&authuser=0"
        val rewritten = AccountSessionGuard.rewriteAuthRedirectUrl(input, 1)
        val params = decodeQueryMap(rewritten)
        assertEquals("1", params["authuser"])
        assertEquals("GlifWebSignIn", params["flowName"])
        assertEquals("zh-CN", params["hl"])
        assertTrue(rewritten.contains("dsh=S-123|456"))
        assertTrue(rewritten.contains("ifkv={abc}"))
        assertEquals("https://antigravity.google.com/u/1/workspace/abc", params["continue"])
    }

    @Test
    fun rewriteAuthRedirectUrl_oauth2AuthSetsAuthuserWithoutMutatingRedirectUri() {
        val rawRedirectUri = "redirect_uri=https%3A%2F%2Fantigravity.google.com%2Fcontinue"
        val input =
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&$rawRedirectUri&scope=openid"
        val rewritten = AccountSessionGuard.rewriteAuthRedirectUrl(input, 2)
        assertTrue(rewritten.contains(rawRedirectUri))
        assertEquals("2", decodeQueryMap(rewritten)["authuser"])
        assertEquals("abc", decodeQueryMap(rewritten)["client_id"])
        assertEquals("openid", decodeQueryMap(rewritten)["scope"])
    }

    @Test
    fun rewriteAuthRedirectUrl_portalOauthStartAndContinuePreserveParamsAndSetAuthuser() {
        val oauthStart = "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F0"
        val rewrittenStart = AccountSessionGuard.rewriteAuthRedirectUrl(oauthStart, 2)
        val startParams = decodeQueryMap(rewrittenStart)
        assertEquals("2", startParams["authuser"])
        assertEquals("/u/2/", startParams["returnTo"])

        val cont = "https://antigravity.google.com/continue?authuser=0&next=/workspace/1"
        val rewrittenCont = AccountSessionGuard.rewriteAuthRedirectUrl(cont, 2)
        val contParams = decodeQueryMap(rewrittenCont)
        assertEquals("2", contParams["authuser"])
        assertEquals("/workspace/1", contParams["next"])
    }

    @Test
    fun rewriteAuthRedirectUrl_doesNotClobberNonPortalContinueTarget() {
        val input = "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmail.google.com%2F"
        assertEquals(input, AccountSessionGuard.rewriteAuthRedirectUrl(input, 2))
    }

    @Test
    fun rewriteAuthRedirectUrl_ignoresNonGoogleDomainsAndSpoofedSubdomains() {
        val evil1 = "https://evil.com/AccountChooser?continue=https%3A%2F%2Fantigravity.google.com%2F"
        val evil2 = "https://accounts.google.com.evil.com/ServiceLogin?continue=https%3A%2F%2Fantigravity.google.com%2F"
        val evil3 = "https://accounts.google.com@evil.com/ServiceLogin"
        val portalPage = "https://antigravity.google.com/u/2"
        assertEquals(evil1, AccountSessionGuard.rewriteAuthRedirectUrl(evil1, 2))
        assertEquals(evil2, AccountSessionGuard.rewriteAuthRedirectUrl(evil2, 2))
        assertEquals(evil3, AccountSessionGuard.rewriteAuthRedirectUrl(evil3, 2))
        assertEquals(portalPage, AccountSessionGuard.rewriteAuthRedirectUrl(portalPage, 2))
    }

    @Test
    fun rewriteAuthRedirectUrl_whenLockedZero_stripsContinueTrailingSlash() {
        val input = "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fantigravity.google.com%2Fu%2F0%2F"
        val rewritten = AccountSessionGuard.rewriteAuthRedirectUrl(input, 0)
        assertEquals("https://antigravity.google.com/u/0/", decodeQueryMap(rewritten)["continue"])
    }

    @Test
    fun rewriteAuthRedirectUrl_nestedGoogleAuthContinueRewritesRecursively() {
        val inner = "https%3A%2F%2Faccounts.google.com%2FCheckCookie%3Fcontinue%3Dhttps%253A%252F%252Fantigravity.google.com%252F"
        val input = "https://accounts.google.com/ServiceLogin?continue=$inner"
        val once = AccountSessionGuard.rewriteAuthRedirectUrl(input, 2)
        val outerParams = decodeQueryMap(once)
        assertEquals("2", outerParams["authuser"])
        val innerDecoded = outerParams["continue"].orEmpty()
        val innerParams = decodeQueryMap(innerDecoded)
        assertEquals("2", innerParams["authuser"])
        assertEquals("https://antigravity.google.com/u/2/", innerParams["continue"])
        assertEquals(once, AccountSessionGuard.rewriteAuthRedirectUrl(once, 2))
    }

    @Test
    fun rewriteAuthRedirectUrl_isIdempotentAndDoesNotDoubleEncode() {
        val inputs = listOf(
            "https://accounts.google.com/AccountChooser?continue=https%3A%2F%2Fantigravity.google.com%2F",
            "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fantigravity.google.com%2Fu%2F2%2F&hl=zh-CN",
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&redirect_uri=https%3A%2F%2Fantigravity.google.com%2Fcontinue&scope=openid",
            "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F0"
        )
        for (input in inputs) {
            val once = AccountSessionGuard.rewriteAuthRedirectUrl(input, 2)
            val twice = AccountSessionGuard.rewriteAuthRedirectUrl(once, 2)
            assertEquals("Idempotency failed for $input", once, twice)
            assertFalse("Double-encoding detected: $once", once.contains("%253A"))
            assertFalse("Double-encoding detected: $once", once.contains("%252F"))
        }
    }

    // --- Group 5: evaluateNavigation (F11, F12, F13) ---

    @Test
    fun evaluateNavigation_allowsCanonicalLockedUrlAndDeepSubpaths() {
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/u/2/", 2, isRedirect = false)
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/u/2/", 2, isRedirect = true)
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2/workspace/abc?x=1",
                2,
                isRedirect = false
            )
        )
    }

    @Test
    fun evaluateNavigation_redirectsTrailingSlashOnLockedAccount() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/u/2", 2, isRedirect = false)
        )
    }

    @Test
    fun evaluateNavigation_redirectsServer302BounceToRootWhenLockedPositive() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/", 2, isRedirect = true)
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/", 2, isRedirect = false)
        )
    }

    @Test
    fun evaluateNavigation_redirectsServer302BounceToU0WhenLockedPositive() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/u/0", 2, isRedirect = true)
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/settings"),
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/u/0/settings", 2, isRedirect = false)
        )
    }

    @Test
    fun evaluateNavigation_redirectsBareAuthuser0BounceWhenLockedPositive() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/?authuser=0", 2, isRedirect = true)
        )
    }

    @Test
    fun evaluateNavigation_allowsIntentionalSwitchToNonZeroSubAccount() {
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/u/3/", 2, isRedirect = false)
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/u/3/", 2, isRedirect = false)
        )
    }

    @Test
    fun evaluateNavigation_redirectsExplicitAuthuserMToCanonicalPortal() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/3/"),
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/?authuser=3", 2, isRedirect = true)
        )
    }

    @Test
    fun evaluateNavigation_allowsOAuthHashCallbackMatchingLockedIndex() {
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/#access_token=ya29&authuser=2&state=/u/2",
                2,
                isRedirect = false
            )
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/#error=interaction_required&state=s1",
                2,
                isRedirect = true
            )
        )
    }

    @Test
    fun evaluateNavigation_blocksOAuthHashCallbackWithAuthuser0WhenLockedPositive() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/#access_token=ya29&authuser=0&state=/u/0",
                2,
                isRedirect = false
            )
        )
    }

    @Test
    fun evaluateNavigation_rewritesAutomaticServiceLoginAndAccountChooserRedirect() {
        val serviceLogin = "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fantigravity.google.com%2F"
        val decision1 = AccountSessionGuard.evaluateNavigation(serviceLogin, 2, isRedirect = true)
        assertTrue(decision1 is NavDecision.REDIRECT)
        val target = (decision1 as NavDecision.REDIRECT).targetUrl
        assertEquals("2", decodeQueryMap(target)["authuser"])
        assertEquals("https://antigravity.google.com/u/2/", decodeQueryMap(target)["continue"])

        val chooserBounce = "https://accounts.google.com/AccountChooser?continue=https%3A%2F%2Fantigravity.google.com%2F"
        val decision2 = AccountSessionGuard.evaluateNavigation(chooserBounce, 2, isRedirect = true)
        assertTrue(decision2 is NavDecision.REDIRECT)
    }

    @Test
    fun evaluateNavigation_allowsAlreadyRewrittenServiceLogin_noRedirectLoop() {
        val rewritten =
            "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fantigravity.google.com%2Fu%2F2%2F&authuser=2"
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(rewritten, 2, isRedirect = true)
        )
    }

    @Test
    fun evaluateNavigation_pendingAccountSwitchAllowsAccountChooserAndChoiceOfU0() {
        val chooser = "https://accounts.google.com/AccountChooser?continue=https%3A%2F%2Fantigravity.google.com%2F"
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                chooser,
                lockedIndex = 2,
                isRedirect = false,
                pendingAccountSwitch = true
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/0/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/?authuser=0",
                lockedIndex = 2,
                isRedirect = true,
                pendingAccountSwitch = true
            )
        )
    }

    @Test
    fun evaluateNavigation_allowsSpecialPortalRoutesAndNonPortalUrls() {
        val allowed = listOf(
            "https://antigravity.google.com/__agy_local/api/conversations",
            "https://antigravity.google.com/environments",
            "https://antigravity.google.com/r/uuid-1",
            "https://antigravity.google.com/remote/abc",
            "https://www.gstatic.com/foo.js",
            "about:blank",
            "http://127.0.0.1:8765/api/ping",
            "intent://open#Intent;end"
        )
        for (url in allowed) {
            assertEquals(
                "Expected ALLOW for $url",
                NavDecision.ALLOW,
                AccountSessionGuard.evaluateNavigation(url, 2, isRedirect = false)
            )
        }
    }

    @Test
    fun evaluateNavigation_fixedPointInvariant_everyRedirectTargetEvaluatesToAllow() {
        val testUrls = listOf(
            "https://antigravity.google.com/",
            "https://antigravity.google.com/u/2/",
            "https://antigravity.google.com/u/0",
            "https://antigravity.google.com/u/0/settings?k=v",
            "https://antigravity.google.com/?authuser=0",
            "https://antigravity.google.com/?authuser=3",
            "https://antigravity.google.com/workspace/abc",
            "https://antigravity.google.com/#access_token=tok&authuser=0",
            "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F0",
            "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fantigravity.google.com%2F",
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=c&redirect_uri=https%3A%2F%2Fantigravity.google.com%2Fcontinue"
        )
        for (locked in listOf(0, 1, 2)) {
            for (isRedirect in listOf(false, true)) {
                for (url in testUrls) {
                    val decision = AccountSessionGuard.evaluateNavigation(url, locked, isRedirect)
                    if (decision is NavDecision.REDIRECT) {
                        val effectiveLocked =
                            AccountSessionGuard.extractAccountIndex(decision.targetUrl)
                                ?.takeIf { decision.targetUrl.startsWith("https://${AccountSessionGuard.PORTAL_HOST}") }
                                ?: locked
                        val second = AccountSessionGuard.evaluateNavigation(
                            decision.targetUrl,
                            effectiveLocked,
                            isRedirect
                        )
                        assertEquals(
                            "Fixed-point violated for $url -> ${decision.targetUrl} (locked=$locked, redirect=$isRedirect)",
                            NavDecision.ALLOW,
                            second
                        )
                    }
                }
            }
        }
    }

    // --- Group 6: sanitizeRestoredUrl (F12, F13) ---

    @Test
    fun sanitizeRestoredUrl_nullBlankAndNonHttpFallbackToLockedPortal() {
        assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.sanitizeRestoredUrl(null, 2))
        assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.sanitizeRestoredUrl("", 2))
        assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.sanitizeRestoredUrl("   ", 2))
        assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.sanitizeRestoredUrl("about:blank", 2))
        assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.sanitizeRestoredUrl("javascript:void(0)", 2))
    }

    @Test
    fun sanitizeRestoredUrl_localBridgeUrlsFallbackToLockedPortal() {
        val localUrls = listOf(
            "http://127.0.0.1:8765/api/conversations",
            "http://localhost:8765/",
            "http://192.168.8.101:8765/",
            "http://10.0.0.2:8080/",
            "http://172.16.0.5/"
        )
        for (url in localUrls) {
            assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.sanitizeRestoredUrl(url, 2))
        }
    }

    @Test
    fun sanitizeRestoredUrl_bareRootU0AndUnprefixedSubroutesFallbackWhenPositive() {
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/u/0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/u/0/workspace/w1", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/environments", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/workspace/w1", 2)
        )
    }

    @Test
    fun sanitizeRestoredUrl_trailingSlashNormalizedOnRestoredPortal() {
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/u/2/", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/1/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/u/1/", -1)
        )
    }

    @Test
    fun sanitizeRestoredUrl_preservesDeepWorkspaceUrlAcrossLinkModeSwitches() {
        assertEquals(
            "https://antigravity.google.com/u/2/workspace/w1?tab=chat",
            AccountSessionGuard.sanitizeRestoredUrl(
                "https://antigravity.google.com/u/2/workspace/w1?tab=chat",
                2
            )
        )
        assertEquals(
            "https://antigravity.google.com/u/2/chat/99",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/u/2/chat/99", 2)
        )
    }

    @Test
    fun sanitizeRestoredUrl_rejectsTransientAuthOauthAndVirtualLocalUrls() {
        val rejected = listOf(
            "https://accounts.google.com/ServiceLogin?continue=...",
            "https://antigravity.google.com/oauth/start",
            "https://antigravity.google.com/continue",
            "https://antigravity.google.com/signin/v2",
            "https://antigravity.google.com/__agy_local/api/ping",
            "https://antigravity.google.com/#access_token=abc&authuser=2"
        )
        for (url in rejected) {
            assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.sanitizeRestoredUrl(url, 2))
        }
    }

    @Test
    fun sanitizeRestoredUrl_rejectsNonPortalAndMalformedUrls() {
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("https://www.google.com", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("not_a_url", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/0/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/", 0)
        )
    }

    // --- Group 7: buildSessionLockJs (F12, F13) ---

    @Test
    fun buildSessionLockJs_trustedTypesSafe_noForbiddenDomSinks() {
        for (idx in listOf(-1, 0, 1, 2)) {
            val js = AccountSessionGuard.buildSessionLockJs(idx)
            val lower = js.lowercase()
            assertFalse("Must not contain <script", lower.contains("<script"))
            assertFalse("Must not contain .innerHTML", js.contains(".innerHTML"))
            assertFalse("Must not contain .outerHTML", js.contains(".outerHTML"))
            assertFalse("Must not contain document.write", js.contains("document.write"))
            assertFalse("Must not contain eval(", lower.contains("eval("))
            assertFalse("Must not contain new Function", js.contains("new Function"))
            assertTrue("Must be wrapped in try/catch IIFE", js.startsWith("(function()") && js.contains("try {"))
        }
    }

    @Test
    fun buildSessionLockJs_setsSessionStorageKeyAndGlobalIndex() {
        val js2 = AccountSessionGuard.buildSessionLockJs(2)
        assertTrue(js2.contains(AccountSessionGuard.SESSION_STORAGE_KEY))
        assertTrue(js2.contains("var idx = 2;"))
        assertTrue(js2.contains("window.__agyLockedSessionIndex = idx;"))
        assertTrue(js2.contains("window.__agyStorageLockInstalled"))

        val js0 = AccountSessionGuard.buildSessionLockJs(0)
        assertTrue(js0.contains(AccountSessionGuard.SESSION_STORAGE_KEY))
        assertTrue(js0.contains("var idx = 0;"))
        assertTrue(js0.contains("window.__agyLockedSessionIndex = idx;"))
    }

    @Test
    fun buildSessionLockJs_patchesHistoryPushAndReplaceStateIdempotently() {
        val js = AccountSessionGuard.buildSessionLockJs(2)
        assertTrue(js.contains("window.__agyHistoryLockInstalled"))
        assertTrue(js.contains("window.history.pushState"))
        assertTrue(js.contains("window.history.replaceState"))
        assertTrue(js.contains("'/environments'"))
        assertTrue(js.contains("'/oauth/'"))
        assertTrue(js.contains("'/continue'"))
        assertTrue(js.contains("'/__agy_local/'"))
        assertTrue(js.contains("access_token="))
    }

    @Test
    fun buildSessionLockJs_negativeIndexClampsToZero() {
        val js = AccountSessionGuard.buildSessionLockJs(-5)
        assertTrue(js.contains("var idx = 0;"))
        assertFalse(js.contains("-5"))
    }

    // --- Group 8: isTrailingSlashSelfRedirect ---

    @Test
    fun isTrailingSlashSelfRedirect_detectsOnlyExactMatchingTrailingSlashLoop() {
        assertTrue(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/1/",
                "https://antigravity.google.com/u/1"
            )
        )
        assertTrue(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/2/?foo=bar",
                "https://antigravity.google.com/u/2?foo=bar"
            )
        )
        assertFalse(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/1/",
                "https://antigravity.google.com/"
            )
        )
        assertFalse(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/1/",
                "https://antigravity.google.com/u/2"
            )
        )
        assertFalse(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/1/settings/",
                "https://antigravity.google.com/u/1/settings"
            )
        )
        assertFalse(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/1/",
                null
            )
        )
    }

    // --- Group 9: M3 Iteration 2 Regression Tests ---

    @Test
    fun pathCanonicalization_blocksDoubleSlashDotSegmentsCaseAndMultiTrailingSlash() {
        assertEquals(0, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com//u/0"))
        assertEquals(1, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/U/1/"))
        assertEquals(0, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/u/2/../0/"))
        assertEquals(0, AccountSessionGuard.extractAccountIndex("//u/0"))
        assertEquals(3, AccountSessionGuard.extractAccountIndex("/U/3/settings"))

        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com//u/0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/1/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/U/1/", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/1/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/1///", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/./u/0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/1/../0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/2/../0/", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/environments/../u/0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F0",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com//oauth/start?returnTo=%2Fu%2F0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/oauth/start?hl=en",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/OAUTH/start?hl=en", 2)
        )

        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation("https://antigravity.google.com/u/2/../0/", 2, isRedirect = true)
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F2%2F&authuser=2"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com//oauth/start?returnTo=%2Fu%2F0",
                2,
                isRedirect = true
            )
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/u/2/../0/", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/1/",
            AccountSessionGuard.sanitizeRestoredUrl("https://antigravity.google.com/u/1///", 2)
        )
    }

    @Test
    fun evaluateNavigation_singleStepFixedPointAcrossIsRedirectAndEffectiveLocked() {
        val u1WithAuth0 = "https://antigravity.google.com/u/1/?authuser=0"
        val d1 = AccountSessionGuard.evaluateNavigation(u1WithAuth0, lockedIndex = 0, isRedirect = true)
        assertEquals(NavDecision.REDIRECT("https://antigravity.google.com/u/1/"), d1)
        val t1 = (d1 as NavDecision.REDIRECT).targetUrl
        assertEquals(NavDecision.ALLOW, AccountSessionGuard.evaluateNavigation(t1, lockedIndex = 0, isRedirect = false))
        assertEquals(NavDecision.ALLOW, AccountSessionGuard.evaluateNavigation(t1, lockedIndex = 1, isRedirect = false))

        val userinfoChooser = "https://user:pass@antigravity.google.com/AccountChooser?authuser=1#"
        val d2 = AccountSessionGuard.evaluateNavigation(userinfoChooser, lockedIndex = -1, isRedirect = true)
        assertEquals(NavDecision.REDIRECT("https://antigravity.google.com/u/1/AccountChooser#"), d2)
        val t2 = (d2 as NavDecision.REDIRECT).targetUrl
        assertEquals(NavDecision.ALLOW, AccountSessionGuard.evaluateNavigation(t2, lockedIndex = 1, isRedirect = false))
        assertEquals(NavDecision.ALLOW, AccountSessionGuard.evaluateNavigation(t2, lockedIndex = -1, isRedirect = true))
    }

    @Test
    fun evaluateNavigation_pendingAccountSwitchToU0DoesNotBounceBackToLockedPositive() {
        val d1 = AccountSessionGuard.evaluateNavigation(
            "https://antigravity.google.com/?authuser=0",
            lockedIndex = 2,
            isRedirect = true,
            pendingAccountSwitch = true
        )
        assertEquals(NavDecision.REDIRECT("https://antigravity.google.com/u/0/"), d1)
        val target = (d1 as NavDecision.REDIRECT).targetUrl
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                target,
                lockedIndex = 2,
                isRedirect = false,
                pendingAccountSwitch = true
            )
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                target,
                lockedIndex = 2,
                isRedirect = true,
                pendingAccountSwitch = true
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                target,
                lockedIndex = 2,
                isRedirect = true,
                pendingAccountSwitch = false
            )
        )
    }

    @Test
    fun evaluateNavigation_oauthHashCallbacksBlockU0PathAndMismatchedRedirectAuthuser() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/0#access_token=ya29.a0&state=/u/2",
                lockedIndex = 2,
                isRedirect = true
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2/../0/#access_token=ya29.a0&state=/u/2",
                lockedIndex = 2,
                isRedirect = false
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/#access_token=ya29.a0&authuser=1&state=/u/2",
                lockedIndex = 2,
                isRedirect = true
            )
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/#access_token=ya29.a0&authuser=1&state=/u/2",
                lockedIndex = 2,
                isRedirect = false
            )
        )
    }

    @Test
    fun rewriteAuthRedirectUrl_doesNotMutateForeignNestedContinueChain() {
        val foreignNested =
            "https://accounts.google.com/AccountChooser?continue=" +
                "https%3A%2F%2Faccounts.google.com%2FServiceLogin%3Fcontinue%3Dhttps%253A%252F%252Fmail.google.com%252F"
        assertEquals(foreignNested, AccountSessionGuard.rewriteAuthRedirectUrl(foreignNested, 2))
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(foreignNested, lockedIndex = 2, isRedirect = true)
        )
    }

    @Test
    fun buildSessionLockJs_includesHostnameGuardCanonicalizationAndStorageTryCatch() {
        val js = AccountSessionGuard.buildSessionLockJs(2)
        assertTrue(js.contains("antigravity.google.com"))
        assertTrue(js.contains("canonicalizePath"))
        assertTrue(js.contains("rewritePathIfNeeded"))
        assertTrue(js.contains("window.sessionStorage"))
        assertFalse(js.lowercase().contains("<script"))
        assertFalse(js.contains(".innerHTML"))
    }

    @Test
    fun isTrailingSlashSelfRedirect_checksSchemePortAndCanonicalizesMultiSlashAndDots() {
        assertTrue(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/1///",
                "https://antigravity.google.com/u/1"
            )
        )
        assertTrue(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/U/2/../1/",
                "https://antigravity.google.com:443/u/1"
            )
        )
        assertFalse(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com:8765/u/1/",
                "https://antigravity.google.com/u/1"
            )
        )
        assertFalse(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "http://antigravity.google.com/u/1/",
                "https://antigravity.google.com/u/1"
            )
        )
    }

    // --- Group 10: M3 Iteration 3 Regression Tests ---

    @Test
    fun percentEncodedDotSegmentsAndBackslashes_cannotBypassAccountLock() {
        assertEquals(0, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/u/2/%2e%2e/0"))
        assertEquals(0, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/u/2/%2E%2E/0/"))
        assertEquals(0, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com/u/2\\..\\0"))
        assertEquals(0, AccountSessionGuard.extractAccountIndex("https://antigravity.google.com\\u\\0"))
        assertEquals(0, AccountSessionGuard.extractAccountIndex("/u/2/%2e%2e/0"))
        assertEquals(2, AccountSessionGuard.extractAccountIndex("\\u\\2"))

        val bypassVectors = listOf(
            "https://antigravity.google.com/u/2/%2e%2e/0",
            "https://antigravity.google.com/u/2/%2E%2E/0/",
            "https://antigravity.google.com/u/2/.%2e/0",
            "https://antigravity.google.com/u/2/%2e./0",
            "https://antigravity.google.com/u/2/..\\/0",
            "https://antigravity.google.com/u/2\\..\\0",
            "https://antigravity.google.com\\u\\0"
        )
        for (vector in bypassVectors) {
            assertEquals(
                "normalizePortalUrl failed for $vector",
                "https://antigravity.google.com/u/2/",
                AccountSessionGuard.normalizePortalUrl(vector, 2)
            )
            assertEquals(
                "evaluateNavigation failed for $vector",
                NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
                AccountSessionGuard.evaluateNavigation(vector, 2, isRedirect = true)
            )
            assertEquals(
                "sanitizeRestoredUrl failed for $vector",
                "https://antigravity.google.com/u/2/",
                AccountSessionGuard.sanitizeRestoredUrl(vector, 2)
            )
        }

        assertTrue(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/2/%2e%2e/1/",
                "https://antigravity.google.com/u/1"
            )
        )
        assertTrue(
            AccountSessionGuard.isTrailingSlashSelfRedirect(
                "https://antigravity.google.com/u/1\\",
                "https://antigravity.google.com/u/1"
            )
        )
    }

    @Test
    fun returnToNormalization_handlesPercentEncodedDotsBackslashesAndRelativeQueries() {
        val encodedTraversal = "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F2%2F%252e%252e%2F0"
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F2%2F&authuser=2"),
            AccountSessionGuard.evaluateNavigation(encodedTraversal, 2, isRedirect = true)
        )

        val relWithQuery = "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F0%3Ffoo%3Dbar"
        val decisionRelQuery = AccountSessionGuard.evaluateNavigation(relWithQuery, 2, isRedirect = true)
        assertTrue(decisionRelQuery is NavDecision.REDIRECT)
        val params = decodeQueryMap((decisionRelQuery as NavDecision.REDIRECT).targetUrl)
        assertEquals("2", params["authuser"])
        assertEquals("/u/2/?foo=bar", params["returnTo"])
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(decisionRelQuery.targetUrl, 2, isRedirect = true)
        )

        val relBackslash = "https://antigravity.google.com/oauth/start?returnTo=%5Cu%5C0%3Ffoo%3Dbar"
        val decisionBackslash = AccountSessionGuard.evaluateNavigation(relBackslash, 2, isRedirect = true)
        assertTrue(decisionBackslash is NavDecision.REDIRECT)
        assertEquals(
            "/u/2/?foo=bar",
            decodeQueryMap((decisionBackslash as NavDecision.REDIRECT).targetUrl)["returnTo"]
        )
    }

    @Test
    fun multiAuthuserQueryParams_stripEmptyInvalidAndConflictingAuthuserParams() {
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/?authuser=&authuser=0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/?authuser=invalid&authuser=0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/2?authuser=&authuser=0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/2?authuser=1&authuser=0", 2)
        )
        assertEquals(
            "https://antigravity.google.com/u/2/?hl=en",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/2?authuser=1&hl=en&authuser=0", 2)
        )

        val multiAuthCases = listOf(
            "https://antigravity.google.com/?authuser=&authuser=0",
            "https://antigravity.google.com/?authuser=invalid&authuser=0",
            "https://antigravity.google.com/u/2?authuser=&authuser=0",
            "https://antigravity.google.com/u/2?authuser=1&authuser=0"
        )
        for (url in multiAuthCases) {
            val decision = AccountSessionGuard.evaluateNavigation(url, 2, isRedirect = true)
            assertEquals(
                "Expected REDIRECT(/u/2) for $url",
                NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
                decision
            )
            assertEquals(
                NavDecision.ALLOW,
                AccountSessionGuard.evaluateNavigation((decision as NavDecision.REDIRECT).targetUrl, 2, isRedirect = true)
            )
        }

        val oauthMultiAuth = "https://antigravity.google.com/oauth/start?authuser=&authuser=0"
        assertEquals(
            "https://antigravity.google.com/oauth/start?authuser=2",
            AccountSessionGuard.rewriteAuthRedirectUrl(oauthMultiAuth, 2)
        )
    }

    @Test
    fun oauthHashCallback_blocksQueryAuthuser0AndMismatchedQueryAuthuserOnRedirect() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2?authuser=0#access_token=ya29.a0",
                lockedIndex = 2,
                isRedirect = true
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2?authuser=0#access_token=ya29.a0",
                lockedIndex = 2,
                isRedirect = false
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2?authuser=1&authuser=0#access_token=ya29.a0",
                lockedIndex = 2,
                isRedirect = false
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2?authuser=1#access_token=ya29.a0",
                lockedIndex = 2,
                isRedirect = true
            )
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2/?authuser=2#access_token=ya29.a0",
                lockedIndex = 2,
                isRedirect = true
            )
        )
    }

    @Test
    fun buildSessionLockJs_enforcesStrictHostnameUnconditionalZeroResetAndUrlParsing() {
        val js2 = AccountSessionGuard.buildSessionLockJs(2)
        assertTrue(js2.contains("if (h !== 'antigravity.google.com') return;"))
        assertFalse(js2.contains("if (h && h !== 'antigravity.google.com') return;"))
        assertTrue(js2.contains("replace(/\\\\/g, '/')"))
        assertTrue(js2.contains("replace(/%2e/gi, '.')"))
        assertFalse(js2.contains("rawStr.indexOf('://')"))

        val js0 = AccountSessionGuard.buildSessionLockJs(0)
        assertTrue(js0.contains("if (h !== 'antigravity.google.com') return;"))
        assertTrue(js0.contains("window.sessionStorage.setItem(storageKey, '0')"))
        assertFalse(js0.contains("!window.sessionStorage.getItem(storageKey)"))
    }

    // --- Group 11: M3 Iteration 4 Regression Tests ---

    @Test
    fun rewriteAuthRedirectUrl_recursesIntoNestedPortalAuthContinueTargets() {
        val chooserToOauth =
            "https://accounts.google.com/AccountChooser?continue=" +
                "https%3A%2F%2Fantigravity.google.com%2Foauth%2Fstart%3FreturnTo%3D%252Fu%252F0"
        val rewritten1 = AccountSessionGuard.rewriteAuthRedirectUrl(chooserToOauth, 2)
        val outer1 = decodeQueryMap(rewritten1)
        assertEquals("2", outer1["authuser"])
        val inner1 = outer1["continue"].orEmpty()
        assertTrue("Expected nested portal authurl to carry authuser=2: $inner1", inner1.contains("authuser=2"))
        assertEquals("/u/2/", decodeQueryMap(inner1)["returnTo"])
        assertEquals(rewritten1, AccountSessionGuard.rewriteAuthRedirectUrl(rewritten1, 2))
        assertEquals(NavDecision.ALLOW, AccountSessionGuard.evaluateNavigation(rewritten1, 2, isRedirect = true))

        val serviceToContinue =
            "https://accounts.google.com/ServiceLogin?continue=" +
                "https%3A%2F%2Fantigravity.google.com%2Fcontinue%3Fauthuser%3D0%26next%3D%252Fu%252F0"
        val rewritten2 = AccountSessionGuard.rewriteAuthRedirectUrl(serviceToContinue, 2)
        val outer2 = decodeQueryMap(rewritten2)
        assertEquals("2", outer2["authuser"])
        val inner2 = outer2["continue"].orEmpty()
        assertEquals("2", decodeQueryMap(inner2)["authuser"])
        assertEquals("/u/0", decodeQueryMap(inner2)["next"])
        assertEquals(rewritten2, AccountSessionGuard.rewriteAuthRedirectUrl(rewritten2, 2))
        assertEquals(NavDecision.ALLOW, AccountSessionGuard.evaluateNavigation(rewritten2, 2, isRedirect = true))

        val circular =
            "https://accounts.google.com/ServiceLogin?continue=" +
                "https%3A%2F%2Fantigravity.google.com%2Foauth%2Fstart%3Fcontinue%3D" +
                "https%253A%252F%252Fantigravity.google.com%252Foauth%252Fstart%253FreturnTo%253D%25252Fu%25252F0"
        val circularRewritten = AccountSessionGuard.rewriteAuthRedirectUrl(circular, 2)
        assertTrue(decodeQueryMap(circularRewritten)["authuser"] == "2")
    }

    @Test
    fun returnToNormalization_handlesLeadingZeroU00AndProtocolRelativePortalUrls() {
        val u00 = "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F00"
        assertEquals(
            "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F2%2F&authuser=2",
            AccountSessionGuard.rewriteAuthRedirectUrl(u00, 2)
        )

        val u00Sub = "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F000%2Fchat%3Fa%3D1%23b"
        val dSub = AccountSessionGuard.evaluateNavigation(u00Sub, 2, isRedirect = true)
        assertTrue(dSub is NavDecision.REDIRECT)
        val subTarget = (dSub as NavDecision.REDIRECT).targetUrl
        assertEquals("/u/2/chat?a=1#b", decodeQueryMap(subTarget)["returnTo"])
        assertEquals(NavDecision.ALLOW, AccountSessionGuard.evaluateNavigation(subTarget, 2, isRedirect = true))

        val protoPortal = "https://antigravity.google.com/oauth/start?returnTo=%2F%2Fantigravity.google.com%2Fu%2F0"
        val rewrittenProto = AccountSessionGuard.rewriteAuthRedirectUrl(protoPortal, 2)
        assertEquals("/u/2/", decodeQueryMap(rewrittenProto)["returnTo"])
        assertEquals(rewrittenProto, AccountSessionGuard.rewriteAuthRedirectUrl(rewrittenProto, 2))

        val protoPortalAuth =
            "https://antigravity.google.com/oauth/start?returnTo=%2F%2Fantigravity.google.com%2Foauth%2Fstart%3FreturnTo%3D%252Fu%252F00"
        val rewrittenProtoAuth = AccountSessionGuard.rewriteAuthRedirectUrl(protoPortalAuth, 2)
        assertEquals(
            "/oauth/start?returnTo=%2Fu%2F2%2F&authuser=2",
            decodeQueryMap(rewrittenProtoAuth)["returnTo"]
        )
        assertEquals(rewrittenProtoAuth, AccountSessionGuard.rewriteAuthRedirectUrl(rewrittenProtoAuth, 2))

        val protoEvil = "https://antigravity.google.com/oauth/start?returnTo=%2F%2Fevil.com%2Fu%2F0"
        val rewrittenEvil = AccountSessionGuard.rewriteAuthRedirectUrl(protoEvil, 2)
        assertEquals("//evil.com/u/0", decodeQueryMap(rewrittenEvil)["returnTo"])
        assertEquals(rewrittenEvil, AccountSessionGuard.rewriteAuthRedirectUrl(rewrittenEvil, 2))
    }

    @Test
    fun asciiTabAndNewlines_strippedConsistentlyAcrossParsingAndDecisions() {
        val vectors = listOf(
            "https://antigravity.google.com\t/u/0",
            "https://antigravity.google.com/u/2/.\n./0",
            "https://antigravity.google.com/u/\t0",
            "https://antigravity.google.com/u/2/.\r\n./00/"
        )
        for (vector in vectors) {
            assertEquals(0, AccountSessionGuard.extractAccountIndex(vector))
            assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.normalizePortalUrl(vector, 2))
            assertEquals(
                NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
                AccountSessionGuard.evaluateNavigation(vector, 2, isRedirect = true)
            )
            assertEquals("https://antigravity.google.com/u/2/", AccountSessionGuard.sanitizeRestoredUrl(vector, 2))
        }

        assertEquals(0, AccountSessionGuard.extractAccountIndex("/u/\t0"))
        assertEquals(0, AccountSessionGuard.extractAccountIndex("/u/2/.\n./0"))

        val tabOnLocked = "https://antigravity.google.com/u/2\t"
        val dLocked = AccountSessionGuard.evaluateNavigation(tabOnLocked, 2, isRedirect = true)
        assertEquals(NavDecision.REDIRECT("https://antigravity.google.com/u/2/"), dLocked)
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation((dLocked as NavDecision.REDIRECT).targetUrl, 2, isRedirect = true)
        )

        val encodedTabReturnTo = "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F%090"
        assertEquals(
            "https://antigravity.google.com/oauth/start?returnTo=%2Fu%2F2%2F&authuser=2",
            AccountSessionGuard.rewriteAuthRedirectUrl(encodedTabReturnTo, 2)
        )
    }

    @Test
    fun oauthHashCallback_stripsTrailingSlashBlocksMismatchedPathIdxAndChecksAllFragmentAuthUsers() {
        assertEquals(
            "https://antigravity.google.com/u/2/#access_token=ya29.a0",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/2/#access_token=ya29.a0", 2)
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2/#access_token=ya29.a0",
                lockedIndex = 2,
                isRedirect = true
            )
        )
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2/#access_token=ya29.a0",
                lockedIndex = 2,
                isRedirect = true
            )
        )

        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/1#access_token=ya29.a0",
                lockedIndex = 2,
                isRedirect = true
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/1#access_token=ya29.a0&authuser=2",
                lockedIndex = 2,
                isRedirect = true
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2#access_token=ya29.a0&authuser=0&authuser=2",
                lockedIndex = 2,
                isRedirect = true
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/2#id_token=jwt&authuser=0",
                lockedIndex = 2,
                isRedirect = false
            )
        )
    }

    @Test
    fun buildSessionLockJs_includesExactOAuthHashRegexUnprefixedFallbackAndHistoryPrototypePatch() {
        val js = AccountSessionGuard.buildSessionLockJs(2)
        assertTrue(js.contains("(?:^#|&)access_token=|(?:^#|&)id_token=|(?:^#|&)error="))
        assertFalse(js.contains("hVal.indexOf('error=')"))
        assertTrue(js.contains("!/^\\/u\\/\\d+(?:\\/|\$)/.test(p)"))
        assertTrue(js.contains("window.History && window.History.prototype"))
        assertTrue(js.contains("this === window.history"))
        assertTrue(js.contains("window.history.pushState"))
        assertTrue(js.contains("window.history.replaceState"))
    }

    @Test
    fun `T5-ASG-01 server 302 redirect to mismatched subaccount snaps back to locked index while explicit click allows switch`() {
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/1",
                lockedIndex = 2,
                isRedirect = true,
                pendingAccountSwitch = false
            )
        )
        assertEquals(
            NavDecision.REDIRECT("https://antigravity.google.com/u/2/workspace/abc?k=v#frag"),
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/1/workspace/abc?k=v&authuser=1#frag",
                lockedIndex = 2,
                isRedirect = true,
                pendingAccountSwitch = false
            )
        )
        // Explicit user click (isRedirect = false) still allows switching to /u/1
        assertEquals(
            NavDecision.ALLOW,
            AccountSessionGuard.evaluateNavigation(
                "https://antigravity.google.com/u/1/",
                lockedIndex = 2,
                isRedirect = false,
                pendingAccountSwitch = false
            )
        )
    }

    @Test
    fun `T5-ASG-02 normalizePortalUrl strips conflicting authuser on u0 when lockedIndex is 0`() {
        assertEquals(
            "https://antigravity.google.com/u/0/",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/0?authuser=2", 0)
        )
        assertEquals(
            "https://antigravity.google.com/u/0/settings?hl=en",
            AccountSessionGuard.normalizePortalUrl("https://antigravity.google.com/u/0/settings?authuser=2&hl=en", 0)
        )
    }

    private fun decodeQueryMap(url: String): Map<String, String> {
        val withoutFrag = url.substringBefore('#')
        val query = withoutFrag.substringAfter('?', "")
        if (query.isEmpty()) return emptyMap()
        return query.split('&')
            .filter { it.isNotEmpty() }
            .associate { pair ->
                val eq = pair.indexOf('=')
                if (eq < 0) {
                    URLDecoder.decode(pair, StandardCharsets.UTF_8.name()) to ""
                } else {
                    val k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8.name())
                    val v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                    k to v
                }
            }
    }
}
