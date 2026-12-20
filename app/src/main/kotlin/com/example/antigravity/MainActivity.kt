package com.example.antigravity

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.*
import android.view.animation.AccelerateDecelerateInterpolator
import android.webkit.*
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    companion object {
        private const val PREFS_NAME = "antigravity_prefs"
        private const val KEY_SESSION_URL = "session_target_url"
        private const val KEY_ACCOUNT_USER_INDEX = "locked_google_authuser_index"
        private const val KEY_LAST_ACTIVE_URL = "session_last_active_url"
        private const val KEY_LOCAL_URL = "local_bridge_target_url"
        private const val KEY_KEEPALIVE_ENABLED = "keepalive_forever_enabled"
        private const val KEY_FAST_IMAGE_UPLOAD = "fast_image_upload_enabled"
        private const val KEY_SHOW_HUD_PILL = "show_channel_hud_pill"
        private const val KEY_BATTERY_PROMPT_SHOWN = "battery_whitelist_prompted"

        // Loads original https://antigravity.google.com WebView UI via AccountSessionGuard
        private const val DEFAULT_LOCAL_URL = ""
        private const val SPLASH_FALLBACK_TIMEOUT_MS = 3500L
        private const val SPLASH_FADE_DURATION_MS = 260L
        private const val DOUBLE_BACK_EXIT_WINDOW_MS = 2000L
        private const val BACK_DEBOUNCE_MS = 120L
        private const val LINK_MONITOR_INTERVAL_MS = 3000L
        private const val LINK_MONITOR_CLOUD_INTERVAL_MS = 1200L

        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.135 Mobile Safari/537.36"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: PersistentWebView
    private var linkStatusBadge: LinkStatusBadgeView? = null
    private var splashOverlay: FrameLayout? = null
    private var customFullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var splashAnimators: MutableList<Animator> = mutableListOf()
    private var splashDismissed = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val initialWebLoadDispatched = AtomicBoolean(false)

    @Volatile
    private var pendingAccountSwitch: Boolean = false

    @Volatile
    private var lastObservedBridgeConnected: Boolean? = null

    private var lastRendererCrashElapsedMs = 0L
    private var rendererCrashCount = 0

    private var backLongPressHandled = false
    private var lastBackDispatchElapsedMs = 0L
    private var lastRootBackElapsedMs = 0L
    private var exitHintToast: Toast? = null
    private var activeConfigDialog: Dialog? = null

    private var connectivityManager: ConnectivityManager? = null
    private var defaultNetworkCallbackRegistered = false
    private var wifiNetworkCallbackRegistered = false

    private val splashTimeoutRunnable = Runnable {
        dismissSplashOverlay()
    }

    private var pollTickCounter = 0

    private val linkMonitorRunnable = object : Runnable {
        override fun run() {
            pollAndApplySeamlessLink()
            pollTickCounter++
            // Every ~30s check PC Local Bridge for instant OTA push; every ~15min check GitHub fallback
            if (pollTickCounter % 10 == 2) {
                OtaUpdateManager.checkForUpdateAsync(
                    this@MainActivity,
                    manualTrigger = false,
                    checkGithubFallback = (pollTickCounter % 300 == 2)
                )
            }
            val nextDelay = if (LocalChannelMultiplexer.currentSnapshot.kind == LinkKind.CLOUD) {
                LINK_MONITOR_CLOUD_INTERVAL_MS
            } else {
                LINK_MONITOR_INTERVAL_MS
            }
            mainHandler.postDelayed(this, nextDelay)
        }
    }

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        if (isKeepAliveEnabled()) {
            KeepAliveService.start(this)
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileUploadCallback
        fileUploadCallback = null
        if (callback == null) return@registerForActivityResult

        var rawUris: Array<Uri>? = null
        try {
            if (result.resultCode == Activity.RESULT_OK) {
                val data = result.data
                if (data != null) {
                    val clipData = data.clipData
                    if (clipData != null && clipData.itemCount > 0) {
                        val uriList = ArrayList<Uri>(clipData.itemCount)
                        for (i in 0 until clipData.itemCount) {
                            clipData.getItemAt(i)?.uri?.let { uriList.add(it) }
                        }
                        if (uriList.isNotEmpty()) {
                            rawUris = uriList.toTypedArray()
                        }
                    } else if (data.data != null) {
                        rawUris = arrayOf(data.data!!)
                    }
                }
            }
        } catch (_: Exception) {
            rawUris = null
        }

        if (rawUris == null) {
            try {
                callback.onReceiveValue(null)
            } catch (_: Exception) {}
            return@registerForActivityResult
        }

        val compressEnabled = isFastImageUploadEnabled()
        val capturedUris = rawUris
        runOnIoExecutor(
            onRejected = {
                mainHandler.post {
                    try {
                        callback.onReceiveValue(null)
                    } catch (_: Exception) {}
                }
            }
        ) {
            val optimized = ImageUploadOptimizer.optimizeUrisIfNeeded(
                applicationContext,
                capturedUris,
                compressEnabled
            )
            val compressedCount = optimized.indices.count { optimized[it] != capturedUris[it] }
            mainHandler.post {
                if (isFinishing || isDestroyed || (::webView.isInitialized && webView.isDestroyedFlag)) {
                    try {
                        callback.onReceiveValue(null)
                    } catch (_: Exception) {}
                    return@post
                }
                if (compressedCount > 0) {
                    Toast.makeText(
                        this@MainActivity,
                        "⚡ 已智能压缩 $compressedCount 张大图加速上传",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                try {
                    callback.onReceiveValue(optimized)
                } catch (_: Exception) {}
            }
        }
    }

    private fun createNetworkCallback(): ConnectivityManager.NetworkCallback {
        return object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                LocalChannelMultiplexer.onNetworkChanged(applicationContext, getSavedLocalUrl())
                mainHandler.post {
                    if (isFinishing || isDestroyed || !::webView.isInitialized || webView.isDestroyedFlag) {
                        return@post
                    }
                    try {
                        webView.setNetworkAvailable(true)
                        warmUpActiveConnection()
                    } catch (_: Exception) {}
                }
            }

            override fun onLost(network: Network) {
                LocalChannelMultiplexer.onNetworkChanged(applicationContext, getSavedLocalUrl())
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                LocalChannelMultiplexer.onNetworkChanged(applicationContext, getSavedLocalUrl())
                if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    mainHandler.post {
                        if (isFinishing || isDestroyed || !::webView.isInitialized || webView.isDestroyedFlag) {
                            return@post
                        }
                        try {
                            webView.setNetworkAvailable(true)
                        } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    private val defaultNetworkCallback = createNetworkCallback()
    private val wifiNetworkCallback = createNetworkCallback()

    private fun isDarkMode(): Boolean {
        val nightModeFlags = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightModeFlags == Configuration.UI_MODE_NIGHT_YES
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val isDark = isDarkMode()
        val adaptiveBgColor = if (isDark) Color.parseColor("#0F172A") else Color.parseColor("#FFFFFF")
        applySystemBarColors(adaptiveBgColor)

        rootContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(adaptiveBgColor)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        webView = createConfiguredWebView(adaptiveBgColor)
        rootContainer.addView(webView)

        val badge = LinkStatusBadgeView(this).apply {
            setOnBadgeClickListener { showSessionConfigDialog(isFirstLaunch = false) }
        }
        linkStatusBadge = badge
        rootContainer.addView(badge)
        updateBadgeVisibility()
        observeLinkState(badge)

        val overlay = createSplashOverlay(isDark, adaptiveBgColor)
        splashOverlay = overlay
        rootContainer.addView(overlay)

        setContentView(rootContainer)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dispatchSmartBackUnified()
            }
        })

        window.decorView.post {
            applyImmersiveFullScreen()
        }

        registerNetworkWatcher()
        bindKeepAliveHeartbeat()
        ensureKeepAliveServiceStarted()

        mainHandler.postDelayed(splashTimeoutRunnable, SPLASH_FALLBACK_TIMEOUT_MS)
        mainHandler.postDelayed(linkMonitorRunnable, LINK_MONITOR_INTERVAL_MS)

        // Start loopback proxy and pre-warm local LAN/USB probe (bounded at 280ms) before initial WebView load
        val pendingSavedState = savedInstanceState
        val proxyReady = AtomicBoolean(false)
        val probeDone = AtomicBoolean(false)
        val deadlineElapsed = AtomicBoolean(false)
        val dispatchInitialLoad = Runnable {
            mainHandler.post {
                if (isFinishing || isDestroyed || !::webView.isInitialized || webView.isDestroyedFlag) {
                    return@post
                }
                if (initialWebLoadDispatched.compareAndSet(false, true)) {
                    performInitialWebViewLoad(pendingSavedState)
                }
            }
        }
        val prewarmTimeoutRunnable = Runnable {
            deadlineElapsed.set(true)
            if (proxyReady.get()) {
                dispatchInitialLoad.run()
            }
        }
        mainHandler.postDelayed(prewarmTimeoutRunnable, 280L)
        runOnIoExecutor {
            try {
                LocalChannelMultiplexer.refreshLinkStateSync(applicationContext, getSavedLocalUrl())
            } finally {
                probeDone.set(true)
                if (proxyReady.get()) {
                    mainHandler.removeCallbacks(prewarmTimeoutRunnable)
                    dispatchInitialLoad.run()
                }
            }
        }
        LocalChannelMultiplexer.startAsync(applicationContext) {
            proxyReady.set(true)
            if (probeDone.get() || deadlineElapsed.get()) {
                mainHandler.removeCallbacks(prewarmTimeoutRunnable)
                dispatchInitialLoad.run()
            }
        }
    }

    private fun performInitialWebViewLoad(savedInstanceState: Bundle?) {
        val lockedIdx = getLockedAccountIndex() ?: 0
        val initialOfficialUrl = getCleanOfficialPortalUrl()
        if (savedInstanceState != null) {
            val restored = webView.restoreState(savedInstanceState)
            val currentRestoredUrl = webView.url
            if (restored == null || isLocalBridgePageUrl(currentRestoredUrl.orEmpty())) {
                webView.loadUrl(initialOfficialUrl)
            } else {
                val sanitized = AccountSessionGuard.sanitizeRestoredUrl(currentRestoredUrl, lockedIdx)
                if (sanitized != currentRestoredUrl) {
                    webView.loadUrl(sanitized)
                }
            }
        } else {
            webView.loadUrl(initialOfficialUrl)
        }
        pollAndApplySeamlessLink()
    }

    private fun isLocalBridgePageUrl(url: String): Boolean {
        return url.contains(":8765") || url.startsWith("http://127.0.0.1") || url.startsWith("http://192.168.")
    }

    private fun getCleanOfficialPortalUrl(): String {
        val lockedIdx = getLockedAccountIndex()
        if (lockedIdx != null && lockedIdx >= 0) {
            return AccountSessionGuard.buildAccountPortalUrl(lockedIdx)
        }
        val saved = getSavedSessionUrl()
        if (!saved.isNullOrBlank() && !isLocalBridgePageUrl(saved)) {
            AccountSessionGuard.extractAccountIndex(saved)?.let { idx ->
                saveLockedAccountIndex(idx)
                return AccountSessionGuard.buildAccountPortalUrl(idx)
            }
            return AccountSessionGuard.sanitizeRestoredUrl(saved, 0)
        }
        saveSessionUrl(AccountSessionGuard.DEFAULT_PORTAL_URL)
        return AccountSessionGuard.DEFAULT_PORTAL_URL
    }

    private fun getLockedAccountIndex(): Int? {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_ACCOUNT_USER_INDEX)) return null
        val v = prefs.getInt(KEY_ACCOUNT_USER_INDEX, -1)
        return if (v >= 0) v else null
    }

    private fun saveLockedAccountIndex(index: Int) {
        val safeIdx = index.coerceAtLeast(0)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(KEY_ACCOUNT_USER_INDEX, safeIdx)
            .putString(KEY_SESSION_URL, AccountSessionGuard.buildAccountPortalUrl(safeIdx))
            .apply()
    }

    private fun clearLockedAccountIndex() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(KEY_ACCOUNT_USER_INDEX)
            .putString(KEY_SESSION_URL, AccountSessionGuard.DEFAULT_PORTAL_URL)
            .apply()
    }

    private fun observeLinkState(badge: LinkStatusBadgeView) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LocalChannelMultiplexer.linkStateFlow.collect { snap ->
                    badge.render(snap)
                    if ((snap.kind == LinkKind.WIRELESS || snap.kind == LinkKind.REMOTE_LAN) &&
                        snap.endpointHost.isNotBlank()
                    ) {
                        saveLocalUrl("http://${snap.endpointHost}:${snap.bridgePort}")
                    }
                    val bridgeConnected = TransparentHistoryAccelerator.isBridgeConnected(snap)
                    val prev = lastObservedBridgeConnected
                    lastObservedBridgeConnected = bridgeConnected
                    if (prev != bridgeConnected && ::webView.isInitialized && !webView.isDestroyedFlag) {
                        val curHost = try {
                            Uri.parse(webView.url ?: "").host
                        } catch (_: Exception) {
                            null
                        }
                        if (curHost?.equals(AccountSessionGuard.PORTAL_HOST, ignoreCase = true) == true) {
                            val flippedLocal = (prev == false && bridgeConnected)
                            webView.evaluateJavascriptSafely(
                                TransparentHistoryAccelerator.buildAcceleratorJs(
                                    bridgeConnected = bridgeConnected,
                                    allowRecoverReload = flippedLocal
                                ),
                                null
                            )
                        }
                    }
                }
            }
        }
    }

    private fun updateBadgeVisibility() {
        linkStatusBadge?.setBadgeVisible(isHudPillEnabled())
    }

    private fun pollAndApplySeamlessLink() {
        if (isFinishing || isDestroyed) return
        val savedLanHint = getSavedLocalUrl()
        val appCtx = applicationContext
        runOnIoExecutor {
            LocalChannelMultiplexer.refreshLinkStateSync(appCtx, savedLanHint)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(bgColor: Int): PersistentWebView {
        val wv = PersistentWebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bgColor)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            keepSessionAliveInBackground = isKeepAliveEnabled()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
        setupWebView(wv)
        return wv
    }

    private fun applySystemBarColors(bgColor: Int) {
        @Suppress("DEPRECATION")
        run {
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = bgColor
            window.navigationBarColor = bgColor
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isDark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val adaptiveBgColor = if (isDark) Color.parseColor("#0F172A") else Color.parseColor("#FFFFFF")
        applySystemBarColors(adaptiveBgColor)
        if (::rootContainer.isInitialized) {
            rootContainer.setBackgroundColor(adaptiveBgColor)
        }
        if (::webView.isInitialized) {
            webView.setBackgroundColor(adaptiveBgColor)
        }
        applyImmersiveFullScreen()
    }

    private fun registerNetworkWatcher() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            connectivityManager = cm
            if (!defaultNetworkCallbackRegistered) {
                cm.registerDefaultNetworkCallback(defaultNetworkCallback)
                defaultNetworkCallbackRegistered = true
            }
            if (!wifiNetworkCallbackRegistered) {
                val wifiRequest = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                cm.registerNetworkCallback(wifiRequest, wifiNetworkCallback)
                wifiNetworkCallbackRegistered = true
            }
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkWatcher() {
        if (defaultNetworkCallbackRegistered) {
            try {
                connectivityManager?.unregisterNetworkCallback(defaultNetworkCallback)
            } catch (_: Exception) {}
            defaultNetworkCallbackRegistered = false
        }
        if (wifiNetworkCallbackRegistered) {
            try {
                connectivityManager?.unregisterNetworkCallback(wifiNetworkCallback)
            } catch (_: Exception) {}
            wifiNetworkCallbackRegistered = false
        }
    }

    private fun bindKeepAliveHeartbeat() {
        KeepAliveService.heartbeatListener = {
            mainHandler.post {
                if (!isFinishing && !isDestroyed && ::webView.isInitialized && !webView.isDestroyedFlag && isKeepAliveEnabled()) {
                    pollAndApplySeamlessLink()
                    warmUpActiveConnection()
                }
            }
        }
    }

    private fun ensureKeepAliveServiceStarted() {
        if (!isKeepAliveEnabled()) {
            KeepAliveService.stop(this)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        KeepAliveService.start(this)
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {}
        }
    }

    private fun maybePromptBatteryWhitelistOnce() {
        if (isFinishing || isDestroyed) return
        if (!isKeepAliveEnabled() || isIgnoringBatteryOptimizations()) return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_PROMPT_SHOWN, false)) return
        prefs.edit().putBoolean(KEY_BATTERY_PROMPT_SHOWN, true).apply()
        mainHandler.postDelayed({
            if (!isFinishing && !isDestroyed && !isIgnoringBatteryOptimizations()) {
                requestBatteryOptimizationExemption()
            }
        }, 1200L)
    }

    private fun warmUpActiveConnection() {
        if (!::webView.isInitialized || webView.isDestroyedFlag) return
        val current = webView.url ?: return
        if (!current.startsWith("http://") && !current.startsWith("https://")) return
        if (current.contains(AccountSessionGuard.ACCOUNTS_HOST) || current.contains("/signin/")) return

        webView.evaluateJavascriptSafely(
            """
            (function() {
                try {
                    if (navigator.onLine === false) return;
                    fetch(window.location.origin + '/favicon.ico?_ka=' + Date.now(), {
                        method: 'HEAD',
                        cache: 'no-store',
                        credentials: 'include',
                        keepalive: true
                    }).catch(function() {});
                } catch (e) {}
            })();
            """.trimIndent(),
            null
        )
    }

    private fun runOnIoExecutor(onRejected: (() -> Unit)? = null, block: () -> Unit) {
        if (isDestroyed || ioExecutor.isShutdown) {
            onRejected?.invoke()
            return
        }
        try {
            ioExecutor.execute(block)
        } catch (_: RejectedExecutionException) {
            onRejected?.invoke()
        } catch (_: Exception) {
            onRejected?.invoke()
        }
    }

    private fun flushCookiesAsync() {
        runOnIoExecutor {
            try {
                CookieManager.getInstance().flush()
            } catch (_: Exception) {}
        }
    }

    private fun createSplashOverlay(isDark: Boolean, bgColor: Int): FrameLayout {
        val density = resources.displayMetrics.density
        val titleColor = if (isDark) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        val subtitleColor = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#64748B")
        val iconCardColor = if (isDark) Color.parseColor("#1E293B") else Color.parseColor("#FFFFFF")
        val iconBorderColor = if (isDark) Color.parseColor("#334155") else Color.parseColor("#E2E8F0")
        val dotColor = if (isDark) Color.parseColor("#60A5FA") else Color.parseColor("#3B82F6")

        val overlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bgColor)
            isClickable = true
            isFocusable = true
        }

        val centerColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val iconContainer = FrameLayout(this).apply {
            val size = dp(82)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                bottomMargin = dp(20)
            }
            background = GradientDrawable().apply {
                setColor(iconCardColor)
                cornerRadius = 22 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), iconBorderColor)
            }
            elevation = dp(10).toFloat()
            clipToOutline = true
        }

        val iconView = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        iconContainer.addView(iconView)
        centerColumn.addView(iconContainer)

        val scaleXAnim = ObjectAnimator.ofFloat(iconContainer, View.SCALE_X, 0.96f, 1.04f).apply {
            duration = 1350L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val scaleYAnim = ObjectAnimator.ofFloat(iconContainer, View.SCALE_Y, 0.96f, 1.04f).apply {
            duration = 1350L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val iconBreathSet = AnimatorSet().apply {
            playTogether(scaleXAnim, scaleYAnim)
            start()
        }
        splashAnimators.add(iconBreathSet)

        val brandTitle = TextView(this).apply {
            text = "Antigravity"
            textSize = 24f
            letterSpacing = 0.04f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(titleColor)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(6)
            }
        }
        centerColumn.addView(brandTitle)

        val subtitle = TextView(this).apply {
            text = "Workspace"
            textSize = 13f
            letterSpacing = 0.08f
            setTextColor(subtitleColor)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(22)
            }
        }
        centerColumn.addView(subtitle)

        val dotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val dotSize = dp(6)
        val dotMargin = dp(4)
        for (i in 0 until 3) {
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    marginStart = dotMargin
                    marginEnd = dotMargin
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                }
                alpha = 0.25f
            }
            dotsRow.addView(dot)

            val dotAnim = ObjectAnimator.ofFloat(dot, View.ALPHA, 0.22f, 0.90f).apply {
                duration = 650L
                startDelay = i * 180L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
            splashAnimators.add(dotAnim)
        }
        centerColumn.addView(dotsRow)

        overlay.addView(centerColumn)
        return overlay
    }

    private fun stopSplashAnimations() {
        splashAnimators.forEach { animator ->
            try {
                animator.cancel()
            } catch (_: Exception) {}
        }
        splashAnimators.clear()
    }

    private fun dismissSplashOverlay(immediate: Boolean = false) {
        if (splashDismissed) return
        splashDismissed = true
        mainHandler.removeCallbacks(splashTimeoutRunnable)

        val overlay = splashOverlay ?: return
        if (overlay.visibility != View.VISIBLE) {
            stopSplashAnimations()
            maybePromptBatteryWhitelistOnce()
            return
        }

        if (immediate) {
            stopSplashAnimations()
            overlay.alpha = 0f
            overlay.visibility = View.GONE
            maybePromptBatteryWhitelistOnce()
            return
        }

        overlay.animate()
            .alpha(0f)
            .setDuration(SPLASH_FADE_DURATION_MS)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                stopSplashAnimations()
                overlay.visibility = View.GONE
                if (!isFinishing && !isDestroyed) {
                    maybePromptBatteryWhitelistOnce()
                }
            }
            .start()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.decorView.post {
                applyImmersiveFullScreen()
            }
        }
    }

    private fun applyImmersiveFullScreen() {
        try {
            val isDark = isDarkMode()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                window.insetsController?.let { controller ->
                    val appearance = if (isDark) 0 else (
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                        )
                    controller.setSystemBarsAppearance(
                        appearance,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    )
                    controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    controller.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                var flags = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                    )
                if (!isDark) {
                    @Suppress("DEPRECATION")
                    flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        @Suppress("DEPRECATION")
                        flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    }
                }
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = flags
            }
        } catch (_: Exception) {}
    }

    private fun getSavedSessionUrl(): String? {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SESSION_URL, null)?.takeIf { it.isNotBlank() }
    }

    private fun saveSessionUrl(url: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SESSION_URL, url.trim()).apply()
    }

    private fun getSavedLocalUrl(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LOCAL_URL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_LOCAL_URL
    }

    private fun saveLocalUrl(url: String) {
        val normalized = url.trim().let {
            if (!it.startsWith("http://") && !it.startsWith("https://")) "http://$it" else it
        }
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LOCAL_URL, normalized).apply()
    }

    private fun getLastActiveUrl(): String? {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_ACTIVE_URL, null)?.takeIf { it.isNotBlank() }
    }

    private fun saveLastActiveUrl(url: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LAST_ACTIVE_URL, url.trim()).apply()
    }

    private fun isKeepAliveEnabled(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_KEEPALIVE_ENABLED, true)
    }

    private fun setKeepAliveEnabled(enabled: Boolean) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_KEEPALIVE_ENABLED, enabled).apply()
        if (::webView.isInitialized) {
            webView.keepSessionAliveInBackground = enabled
        }
        ensureKeepAliveServiceStarted()
    }

    private fun isFastImageUploadEnabled(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_FAST_IMAGE_UPLOAD, true)
    }

    private fun setFastImageUploadEnabled(enabled: Boolean) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_FAST_IMAGE_UPLOAD, enabled).apply()
    }

    private fun isHudPillEnabled(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_SHOW_HUD_PILL, true)
    }

    private fun setHudPillEnabled(enabled: Boolean) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_SHOW_HUD_PILL, enabled).apply()
        updateBadgeVisibility()
    }

    private fun persistNavigatedUrl(currentUrl: String?) {
        val url = currentUrl ?: return
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        if (isLocalBridgePageUrl(url)) return

        val parsedHost = try {
            Uri.parse(url).host?.lowercase()
        } catch (_: Exception) {
            null
        }
        val parsedPath = try {
            Uri.parse(url).path.orEmpty()
        } catch (_: Exception) {
            ""
        }

        if (parsedHost == AccountSessionGuard.PORTAL_HOST &&
            !parsedPath.startsWith("/__agy_local") &&
            !parsedPath.startsWith("/oauth") &&
            !parsedPath.startsWith("/continue") &&
            !parsedPath.startsWith("/signin")
        ) {
            AccountSessionGuard.extractAccountIndex(url)?.let { idx ->
                if (idx > 0 || pendingAccountSwitch || getLockedAccountIndex() == null) {
                    saveLockedAccountIndex(idx)
                }
            }
        }

        if (url.contains("/signin/") || url.contains("/oauth") || url.contains(AccountSessionGuard.ACCOUNTS_HOST)) {
            return
        }

        val lockedIdx = getLockedAccountIndex() ?: 0
        val sanitized = AccountSessionGuard.sanitizeRestoredUrl(url, lockedIdx)
        saveLastActiveUrl(sanitized)

        if (parsedHost == AccountSessionGuard.PORTAL_HOST) {
            val explicitIdx = AccountSessionGuard.extractAccountIndex(sanitized)
            if (explicitIdx != null && (explicitIdx > 0 || getLockedAccountIndex() == null)) {
                saveLockedAccountIndex(explicitIdx)
            } else if (getSavedSessionUrl().isNullOrBlank() && lockedIdx == 0) {
                saveSessionUrl(AccountSessionGuard.DEFAULT_PORTAL_URL)
            }
        }
    }

    private fun showSessionConfigDialog(isFirstLaunch: Boolean) {
        if (isFinishing || isDestroyed) return
        if (activeConfigDialog?.isShowing == true) return

        val dialog = Dialog(this)
        activeConfigDialog = dialog
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCancelable(!isFirstLaunch)

        val context = this
        val density = resources.displayMetrics.density

        val scrollWrapper = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 16 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val titleView = TextView(context).apply {
            text = "Antigravity 连接状态与设置"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        card.addView(titleView)

        val snap = LocalChannelMultiplexer.currentSnapshot
        val totalMb = String.format("%.2f MB", snap.totalBytesForwarded / 1048576.0)
        val liveKb = snap.speedBps / 1024
        val statusSummary = when (snap.kind) {
            LinkKind.WIRED -> "🟢 真实链路验证: USB 有线隧道 (127.0.0.1:8765 · ${snap.rttMs ?: 1}ms)\n📊 活跃连接: ${snap.activeTunnels} 条 | 实时速率: ${liveKb} KB/s | 累计经电脑转发: $totalMb"
            LinkKind.WIRELESS -> "🟢 真实链路验证: Wi-Fi 无线隧道 (${snap.endpointHost}:8765 · ${snap.rttMs ?: 2}ms)\n📊 活跃连接: ${snap.activeTunnels} 条 | 实时速率: ${liveKb} KB/s | 累计经电脑转发: $totalMb"
            LinkKind.REMOTE_LAN -> "🟢 真实链路验证: 组网隧道 (${snap.endpointHost}:8765 · ${snap.rttMs ?: 10}ms)\n📊 活跃连接: ${snap.activeTunnels} 条 | 累计经电脑转发: $totalMb"
            LinkKind.CLOUD -> "🔵 当前通道: 手机独立云端网络 | 累计流量: $totalMb"
            LinkKind.OFFLINE -> "🔴 当前网络未连接"
        }

        val statusCard = TextView(context).apply {
            text = statusSummary
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            setLineSpacing(0f, 1.3f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(8) }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1120"))
                cornerRadius = 10 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
            }
        }
        card.addView(statusCard)

        val pcHostLabel = TextView(context).apply {
            text = "电脑端无线 IP（同 Wi-Fi 下支持 UDP 自动发现，也可手动指定）"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(4))
        }
        card.addView(pcHostLabel)

        val pcHostInput = EditText(context).apply {
            hint = "http://电脑局域网IP:8765 (留空自动发现)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13.5f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
            }
            val saved = getSavedLocalUrl()
            setText(saved)
            setSelection(saved.length)
        }
        card.addView(pcHostInput)

        val optionsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(8))
        }

        fun createToggleItem(
            labelProvider: () -> String,
            activeProvider: () -> Boolean,
            onToggle: () -> Unit
        ): TextView {
            return TextView(context).apply {
                textSize = 12.5f
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(6)
                }
                isClickable = true
                isFocusable = true

                fun refreshStyle() {
                    val active = activeProvider()
                    text = labelProvider()
                    setTextColor(Color.parseColor(if (active) "#86EFAC" else "#CBD5E1"))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#0F172A"))
                        cornerRadius = 8 * density
                        setStroke(
                            (1 * density).toInt().coerceAtLeast(1),
                            Color.parseColor(if (active) "#16A34A" else "#475569")
                        )
                    }
                }
                refreshStyle()
                setOnClickListener {
                    onToggle()
                    refreshStyle()
                }
            }
        }

        optionsBox.addView(
            createToggleItem(
                labelProvider = {
                    if (isHudPillEnabled()) "🧭 右上角连接状态角标: 显示中 (可按住拖动位置)"
                    else "🧭 右上角连接状态角标: 已隐藏"
                },
                activeProvider = { isHudPillEnabled() },
                onToggle = { setHudPillEnabled(!isHudPillEnabled()) }
            )
        )

        optionsBox.addView(
            createToggleItem(
                labelProvider = {
                    if (isKeepAliveEnabled()) "🛡️ 后台永久保活防刷新: 已开启"
                    else "🛡️ 后台永久保活防刷新: 已关闭"
                },
                activeProvider = { isKeepAliveEnabled() },
                onToggle = { setKeepAliveEnabled(!isKeepAliveEnabled()) }
            )
        )

        optionsBox.addView(
            createToggleItem(
                labelProvider = {
                    if (isIgnoringBatteryOptimizations()) "🔋 系统省电白名单: 已豁免"
                    else "🔋 系统省电白名单: 未开启 (点击一键加入防杀后台)"
                },
                activeProvider = { isIgnoringBatteryOptimizations() },
                onToggle = {
                    if (!isIgnoringBatteryOptimizations()) {
                        dialog.dismiss()
                        requestBatteryOptimizationExemption()
                    }
                }
            )
        )

        optionsBox.addView(
            createToggleItem(
                labelProvider = {
                    if (isFastImageUploadEnabled()) "⚡ 大图上传智能压缩加速: 已开启"
                    else "⚡ 大图上传智能压缩加速: 已关闭"
                },
                activeProvider = { isFastImageUploadEnabled() },
                onToggle = { setFastImageUploadEnabled(!isFastImageUploadEnabled()) }
            )
        )

        val checkOtaBtn = TextView(context).apply {
            val curVer = OtaUpdateManager.getInstalledVersionName(context)
            text = "⬇️ 检查并拉取最新更新 (当前 v$curVer · 电脑改完自动推送)"
            textSize = 12.5f
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(6)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#16A34A"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                OtaUpdateManager.checkForUpdateAsync(
                    this@MainActivity,
                    manualTrigger = true,
                    checkGithubFallback = true
                )
                applyImmersiveFullScreen()
            }
        }
        optionsBox.addView(checkOtaBtn)

        val accountSlotLabel = TextView(context).apply {
            val curIdx = getLockedAccountIndex()
            val suffix = if (curIdx != null) " (已锁定 u/$curIdx，切换链路绝不跳回主号)" else " (点击数字秒切并锁定对应谷歌子号)"
            text = "👤 谷歌多账号槽位锁定$suffix"
            textSize = 11.5f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, dp(4), 0, dp(6))
        }
        optionsBox.addView(accountSlotLabel)

        val slotRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 7f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val currentLockedIdx = getLockedAccountIndex()
        for (slotIdx in 0..6) {
            val isSelected = (currentLockedIdx == slotIdx)
            slotRow.addView(TextView(context).apply {
                text = "u/$slotIdx"
                textSize = 12f
                gravity = Gravity.CENTER
                setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(Color.parseColor(if (isSelected) "#FFFFFF" else "#94A3B8"))
                setPadding(0, dp(7), 0, dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isSelected) "#2563EB" else "#0F172A"))
                    cornerRadius = 6 * density
                    setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor(if (isSelected) "#60A5FA" else "#334155"))
                }
                setOnClickListener {
                    pendingAccountSwitch = false
                    saveLockedAccountIndex(slotIdx)
                    val targetPortal = AccountSessionGuard.buildAccountPortalUrl(slotIdx)
                    saveLastActiveUrl(targetPortal)
                    dialog.dismiss()
                    webView.loadUrl(targetPortal)
                    applyImmersiveFullScreen()
                }
            })
        }
        optionsBox.addView(slotRow)

        val switchAccountBtn = TextView(context).apply {
            text = "🔄 打开谷歌账号选择器 (AccountChooser 添加/选号)"
            textSize = 12.5f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#0284C7"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                pendingAccountSwitch = true
                val chooserUrl = "https://${AccountSessionGuard.ACCOUNTS_HOST}/AccountChooser?continue=${URLEncoder.encode(AccountSessionGuard.DEFAULT_PORTAL_URL, "UTF-8")}"
                webView.loadUrl(chooserUrl)
                applyImmersiveFullScreen()
            }
        }
        optionsBox.addView(switchAccountBtn)

        val clearSessionBtn = TextView(context).apply {
            text = "🧹 清除登录凭证并重登 (仅手动点击时清除)"
            textSize = 11.5f
            setTextColor(Color.parseColor("#F87171"))
            setPadding(dp(4), dp(8), 0, dp(2))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                CookieManager.getInstance().removeAllCookies {
                    flushCookiesAsync()
                    clearLockedAccountIndex()
                    pendingAccountSwitch = true
                    saveLastActiveUrl(AccountSessionGuard.DEFAULT_PORTAL_URL)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && ::webView.isInitialized && !webView.isDestroyedFlag) {
                            webView.clearCache(true)
                            val chooserUrl = "https://${AccountSessionGuard.ACCOUNTS_HOST}/AccountChooser?continue=${URLEncoder.encode(AccountSessionGuard.DEFAULT_PORTAL_URL, "UTF-8")}"
                            webView.loadUrl(chooserUrl)
                            applyImmersiveFullScreen()
                        }
                    }
                }
            }
        }
        optionsBox.addView(clearSessionBtn)
        card.addView(optionsBox)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        if (!isFirstLaunch) {
            val cancelBtn = Button(context).apply {
                text = "关闭"
                setTextColor(Color.parseColor("#94A3B8"))
                setBackgroundColor(Color.TRANSPARENT)
                textSize = 14f
                setOnClickListener {
                    dialog.dismiss()
                    applyImmersiveFullScreen()
                }
            }
            buttonRow.addView(cancelBtn)
        }

        val saveBtn = Button(context).apply {
            text = "保存并立即重检链路"
            setTextColor(Color.WHITE)
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = 8 * density
            }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                val rawLan = pcHostInput.text.toString().trim()
                if (rawLan.isNotEmpty()) {
                    saveLocalUrl(rawLan)
                }
                dialog.dismiss()
                LocalChannelMultiplexer.onNetworkChanged(applicationContext, getSavedLocalUrl())
                pollAndApplySeamlessLink()
                applyImmersiveFullScreen()
            }
        }
        buttonRow.addView(saveBtn)
        card.addView(buttonRow)

        scrollWrapper.addView(card)
        dialog.setContentView(scrollWrapper)

        dialog.setOnDismissListener {
            activeConfigDialog = null
            applyImmersiveFullScreen()
        }

        if (isFirstLaunch) {
            dialog.setOnCancelListener {
                finish()
            }
        }

        dialog.show()

        dialog.window?.let { win ->
            val displayMetrics = resources.displayMetrics
            win.setLayout(
                (displayMetrics.widthPixels * 0.92).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "WebViewClientOnReceivedSslError")
    private fun setupWebView(targetWebView: PersistentWebView) {
        val settings = targetWebView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.allowContentAccess = true
        settings.allowFileAccess = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.setSupportMultipleWindows(false)
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.userAgentString = CHROME_UA
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            settings.offscreenPreRaster = true
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(targetWebView, true)

        targetWebView.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun stashBody(reqId: String?, bodyBase64: String?) {
                if (reqId.isNullOrBlank() || bodyBase64 == null) return
                try {
                    val bytes = if (bodyBase64.isEmpty()) {
                        ByteArray(0)
                    } else {
                        android.util.Base64.decode(bodyBase64, android.util.Base64.DEFAULT)
                    }
                    TransparentHistoryAccelerator.stashRequestBody(reqId, bytes)
                } catch (_: Exception) {
                }
            }

            @android.webkit.JavascriptInterface
            fun isBridgeConnected(): Boolean {
                return TransparentHistoryAccelerator.isBridgeConnected(LocalChannelMultiplexer.currentSnapshot)
            }

            @android.webkit.JavascriptInterface
            fun getRelayPort(): Int {
                return LocalChannelMultiplexer.localRelayPort
            }
        }, "__agyLocalRpc")

        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                val initBridgeConnected = TransparentHistoryAccelerator.isBridgeConnected(
                    LocalChannelMultiplexer.currentSnapshot
                )
                WebViewCompat.addDocumentStartJavaScript(
                    targetWebView,
                    TransparentHistoryAccelerator.buildAcceleratorJs(initBridgeConnected),
                    setOf("https://${AccountSessionGuard.PORTAL_HOST}")
                )
            }
        } catch (_: Throwable) {
        }

        targetWebView.webViewClient = object : WebViewClient() {
            private fun injectPortalScripts(view: WebView?, url: String?) {
                val parsedUri = try {
                    Uri.parse(url ?: "")
                } catch (_: Exception) {
                    null
                }
                val host = parsedUri?.host ?: return
                if (!host.equals(AccountSessionGuard.PORTAL_HOST, ignoreCase = true)) return

                val lockedIdx = getLockedAccountIndex() ?: 0
                val bridgeConnected = TransparentHistoryAccelerator.isBridgeConnected(
                    LocalChannelMultiplexer.currentSnapshot
                )
                lastObservedBridgeConnected = bridgeConnected

                val sessionLockJs = AccountSessionGuard.buildSessionLockJs(lockedIdx)
                val accelJs = TransparentHistoryAccelerator.buildAcceleratorJs(bridgeConnected)
                if (view is PersistentWebView) {
                    view.evaluateJavascriptSafely(sessionLockJs, null)
                    view.evaluateJavascriptSafely(accelJs, null)
                } else {
                    view?.evaluateJavascript(sessionLockJs, null)
                    view?.evaluateJavascript(accelJs, null)
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                TransparentHistoryAccelerator.shouldInterceptRequest(applicationContext, request)?.let {
                    return it
                }
                WebSubresourceCache.maybeServeStaticAsset(applicationContext, request)?.let {
                    return it
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                dismissSplashOverlay()
                injectPortalScripts(view, url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                persistNavigatedUrl(url)

                val urlStr = url ?: return
                val parsedUri = try {
                    Uri.parse(urlStr)
                } catch (_: Exception) {
                    null
                }
                val host = parsedUri?.host ?: return
                if (!pendingAccountSwitch && host.equals(AccountSessionGuard.PORTAL_HOST, ignoreCase = true)) {
                    val lockedIdx = getLockedAccountIndex() ?: 0
                    val lockJs = AccountSessionGuard.buildSessionLockJs(lockedIdx)
                    if (view is PersistentWebView) {
                        view.evaluateJavascriptSafely(lockJs, null)
                    } else {
                        view?.evaluateJavascript(lockJs, null)
                    }
                    val decision = AccountSessionGuard.evaluateNavigation(
                        url = urlStr,
                        lockedIndex = lockedIdx,
                        isRedirect = false,
                        pendingAccountSwitch = false
                    )
                    if (decision is NavDecision.REDIRECT &&
                        decision.targetUrl != urlStr
                    ) {
                        view?.loadUrl(decision.targetUrl)
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                dismissSplashOverlay()
                persistNavigatedUrl(url)
                flushCookiesAsync()

                val parsedUri = try {
                    Uri.parse(url ?: "")
                } catch (_: Exception) {
                    null
                }
                val host = parsedUri?.host ?: return
                if (!host.equals(AccountSessionGuard.PORTAL_HOST, ignoreCase = true)) return

                val path = parsedUri.path.orEmpty()
                val resolvedIdx = AccountSessionGuard.extractAccountIndex(url)
                val isResolvedPortalRoute = resolvedIdx != null ||
                    (path.length > 1 &&
                        !path.startsWith("/oauth") &&
                        !path.startsWith("/continue") &&
                        !path.startsWith("/signin"))
                if (isResolvedPortalRoute) {
                    pendingAccountSwitch = false
                }

                injectPortalScripts(view, url)

                val styleJs = """
                    (function() {
                        try {
                            if (!document.getElementById('__agy_mobile_style') && document.head) {
                                var style = document.createElement('style');
                                style.id = '__agy_mobile_style';
                                style.textContent = '::-webkit-scrollbar { display: none !important; }';
                                document.head.appendChild(style);

                                var origins = [
                                    'https://daily-cloudcode-pa.googleapis.com',
                                    'https://generativelanguage.googleapis.com',
                                    'https://www.gstatic.com',
                                    'https://fonts.gstatic.com',
                                    'https://apis.google.com',
                                    'https://lh3.googleusercontent.com'
                                ];
                                for (var i = 0; i < origins.length; i++) {
                                    var link = document.createElement('link');
                                    link.rel = 'preconnect';
                                    link.href = origins[i];
                                    link.crossOrigin = 'anonymous';
                                    document.head.appendChild(link);
                                }
                            }
                        } catch (e) {}
                    })();
                """.trimIndent()
                if (view is PersistentWebView) {
                    view.evaluateJavascriptSafely(styleJs, null)
                } else {
                    view?.evaluateJavascript(styleJs, null)
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                val host = try {
                    Uri.parse(error?.url ?: "").host
                } catch (_: Exception) {
                    null
                }
                if (LocalDiscoveryManager.isPrivateOrLocalHost(host)) {
                    handler?.proceed()
                } else {
                    handler?.cancel()
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                mainHandler.post {
                    recoverFromRendererGone()
                }
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    dismissSplashOverlay()
                    pollAndApplySeamlessLink()
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request?.isForMainFrame == false) return false
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    val urlStr = uri.toString()
                    val lockedIdx = getLockedAccountIndex() ?: 0
                    val isRedirect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request.isRedirect else false
                    val hostLower = uri.host?.lowercase().orEmpty()
                    val pathStr = uri.path.orEmpty()
                    if (!isRedirect && (hostLower.contains("accounts.google.com") ||
                            pathStr.startsWith("/oauth") ||
                            pathStr.startsWith("/signin") ||
                            AccountSessionGuard.extractAccountIndex(urlStr) != null)
                    ) {
                        pendingAccountSwitch = true
                    }
                    return when (
                        val decision = AccountSessionGuard.evaluateNavigation(
                            url = urlStr,
                            lockedIndex = lockedIdx,
                            isRedirect = isRedirect,
                            pendingAccountSwitch = pendingAccountSwitch
                        )
                    ) {
                        is NavDecision.ALLOW -> {
                            if (uri.host?.equals(AccountSessionGuard.PORTAL_HOST, ignoreCase = true) == true) {
                                val path = uri.path.orEmpty()
                                val isAuthPath = path.startsWith("/oauth") ||
                                    path.startsWith("/continue") ||
                                    path.startsWith("/signin") ||
                                    path.startsWith("/__agy_local")
                                if (!isAuthPath) {
                                    val idx = AccountSessionGuard.extractAccountIndex(urlStr)
                                    if (pendingAccountSwitch) {
                                        if (idx != null) saveLockedAccountIndex(idx)
                                        pendingAccountSwitch = false
                                    } else if (!isRedirect && idx != null) {
                                        saveLockedAccountIndex(idx)
                                    }
                                }
                            }
                            false
                        }
                        is NavDecision.REDIRECT -> {
                            val targetUri = try {
                                Uri.parse(decision.targetUrl)
                            } catch (_: Exception) {
                                null
                            }
                            val targetHost = targetUri?.host
                            val targetPath = targetUri?.path.orEmpty()
                            if (targetHost?.equals(AccountSessionGuard.PORTAL_HOST, ignoreCase = true) == true &&
                                !targetPath.startsWith("/oauth") &&
                                !targetPath.startsWith("/continue") &&
                                !targetPath.startsWith("/signin") &&
                                !targetPath.startsWith("/__agy_local")
                            ) {
                                val targetIdx = AccountSessionGuard.extractAccountIndex(decision.targetUrl)
                                if (pendingAccountSwitch) {
                                    if (targetIdx != null) saveLockedAccountIndex(targetIdx)
                                    pendingAccountSwitch = false
                                } else if (!isRedirect && targetIdx != null && targetIdx > 0 && targetIdx != lockedIdx) {
                                    saveLockedAccountIndex(targetIdx)
                                }
                            }
                            if (view?.url != decision.targetUrl) {
                                view?.loadUrl(decision.targetUrl)
                            }
                            true
                        }
                    }
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        targetWebView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.let { req ->
                    val originHost = req.origin?.host
                    if (originHost?.endsWith("google.com") == true ||
                        LocalDiscoveryManager.isPrivateOrLocalHost(originHost)
                    ) {
                        req.grant(req.resources)
                    } else {
                        req.deny()
                    }
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customFullscreenView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customFullscreenView = view
                customViewCallback = callback
                rootContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                applyImmersiveFullScreen()
            }

            override fun onHideCustomView() {
                val view = customFullscreenView ?: return
                rootContainer.removeView(view)
                customFullscreenView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                applyImmersiveFullScreen()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                try {
                    fileUploadCallback?.onReceiveValue(null)
                } catch (_: Exception) {}
                fileUploadCallback = filePathCallback

                return try {
                    val contentIntent = buildFileChooserIntent(fileChooserParams)
                    val chooserTitle = fileChooserParams?.title?.toString()?.takeIf { it.isNotBlank() } ?: "选择文件"
                    fileChooserLauncher.launch(Intent.createChooser(contentIntent, chooserTitle))
                    true
                } catch (_: Exception) {
                    try {
                        fileUploadCallback?.onReceiveValue(null)
                    } catch (_: Exception) {}
                    fileUploadCallback = null
                    false
                }
            }
        }
    }

    private fun recoverFromRendererGone() {
        if (isFinishing || isDestroyed) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRendererCrashElapsedMs < 2000L) {
            rendererCrashCount++
            if (rendererCrashCount > 3) return
        } else {
            rendererCrashCount = 1
        }
        lastRendererCrashElapsedMs = now

        try {
            val lockedIdx = getLockedAccountIndex() ?: 0
            val rawCandidate = getLastActiveUrl() ?: getSavedSessionUrl()
            val restoreTarget = AccountSessionGuard.sanitizeRestoredUrl(rawCandidate, lockedIdx)
            val isDark = isDarkMode()
            val bgColor = if (isDark) Color.parseColor("#0F172A") else Color.parseColor("#FFFFFF")

            if (::webView.isInitialized) {
                try {
                    webView.keepSessionAliveInBackground = false
                    rootContainer.removeView(webView)
                    webView.destroy()
                } catch (_: Exception) {}
            }

            val freshWebView = createConfiguredWebView(bgColor)
            webView = freshWebView
            rootContainer.addView(freshWebView, 0)
            freshWebView.loadUrl(restoreTarget)
        } catch (_: Exception) {}
    }

    private fun buildFileChooserIntent(fileChooserParams: WebChromeClient.FileChooserParams?): Intent {
        val rawAcceptTypes = fileChooserParams?.acceptTypes.orEmpty()
        val resolvedMimeTypes = LinkedHashSet<String>()

        for (raw in rawAcceptTypes) {
            for (token in raw.split(",")) {
                val trimmed = token.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed == "*" || trimmed == "*/*") {
                    resolvedMimeTypes.clear()
                    resolvedMimeTypes.add("*/*")
                    break
                }
                if (trimmed.startsWith(".")) {
                    val ext = trimmed.removePrefix(".").lowercase()
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    if (!mime.isNullOrBlank()) {
                        resolvedMimeTypes.add(mime)
                    }
                } else if (trimmed.contains("/")) {
                    resolvedMimeTypes.add(trimmed)
                }
            }
            if (resolvedMimeTypes.contains("*/*")) break
        }

        return Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            when {
                resolvedMimeTypes.isEmpty() || resolvedMimeTypes.contains("*/*") -> {
                    type = "*/*"
                }
                resolvedMimeTypes.size == 1 -> {
                    type = resolvedMimeTypes.first()
                }
                else -> {
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, resolvedMimeTypes.toTypedArray())
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) {
            webView.saveState(outState)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null && ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            if (ev.pointerCount >= 3) {
                showSessionConfigDialog(isFirstLaunch = false)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        OtaUpdateManager.onActivityResumeCheckPendingInstall(this)
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
            pollAndApplySeamlessLink()
            warmUpActiveConnection()
        }
        OtaUpdateManager.checkForUpdateAsync(this, manualTrigger = false, checkGithubFallback = false)
        mainHandler.removeCallbacks(linkMonitorRunnable)
        mainHandler.postDelayed(linkMonitorRunnable, LINK_MONITOR_INTERVAL_MS)
        if (isKeepAliveEnabled() && !KeepAliveService.isRunning) {
            KeepAliveService.start(this)
        }
    }

    override fun onPause() {
        super.onPause()
        if (::webView.isInitialized) {
            persistNavigatedUrl(webView.url)
            if (!isKeepAliveEnabled()) {
                webView.onPause()
            }
        }
        flushCookiesAsync()
    }

    override fun onStop() {
        super.onStop()
        flushCookiesAsync()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        KeepAliveService.heartbeatListener = null
        unregisterNetworkWatcher()
        try {
            splashOverlay?.animate()?.cancel()
        } catch (_: Exception) {}
        stopSplashAnimations()
        try {
            activeConfigDialog?.setOnDismissListener(null)
            activeConfigDialog?.setOnCancelListener(null)
            if (activeConfigDialog?.isShowing == true) {
                activeConfigDialog?.dismiss()
            }
        } catch (_: Exception) {}
        activeConfigDialog = null
        try {
            fileUploadCallback?.onReceiveValue(null)
        } catch (_: Exception) {}
        fileUploadCallback = null
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {}
        if (::webView.isInitialized) {
            try {
                webView.keepSessionAliveInBackground = false
                if (::rootContainer.isInitialized) {
                    rootContainer.removeView(webView)
                }
                webView.destroy()
            } catch (_: Exception) {}
        }
        try {
            ioExecutor.shutdownNow()
        } catch (_: Exception) {}
        LocalChannelMultiplexer.stop()
        super.onDestroy()
    }

    private fun dispatchSmartBackUnified() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBackDispatchElapsedMs < BACK_DEBOUNCE_MS) return
        lastBackDispatchElapsedMs = now

        if (customFullscreenView != null) {
            webView.webChromeClient?.onHideCustomView()
            return
        }

        if (!::webView.isInitialized || webView.isDestroyedFlag) {
            handleRootDoubleBackExit()
            return
        }

        val resolved = AtomicBoolean(false)
        val fallbackRunnable = Runnable {
            if (resolved.compareAndSet(false, true)) {
                proceedWebHistoryOrRootBack()
            }
        }
        mainHandler.postDelayed(fallbackRunnable, 180L)

        webView.evaluateJavascriptSafely(
            """
            (function() {
                try {
                    if (document.fullscreenElement) {
                        document.exitFullscreen();
                        return 'CLOSED';
                    }
                    var selectors = 'dialog[open], [aria-modal="true"], [role="dialog"], [role="menu"], [role="listbox"], .monaco-quick-input-widget';
                    var nodes = document.querySelectorAll(selectors);
                    var visibleOverlay = null;
                    for (var i = nodes.length - 1; i >= 0; i--) {
                        var el = nodes[i];
                        var style = window.getComputedStyle(el);
                        var rect = el.getBoundingClientRect();
                        if (style.display !== 'none' && style.visibility !== 'hidden' && parseFloat(style.opacity || '1') > 0.05 && rect.width > 10 && rect.height > 10) {
                            visibleOverlay = el;
                            break;
                        }
                    }
                    if (visibleOverlay) {
                        var target = document.activeElement || visibleOverlay;
                        var kd = new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true });
                        var ku = new KeyboardEvent('keyup', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true });
                        target.dispatchEvent(kd);
                        target.dispatchEvent(ku);
                        document.dispatchEvent(kd);
                        window.dispatchEvent(kd);

                        var closeBtn = visibleOverlay.querySelector('[aria-label*="Close" i], [aria-label*="关闭"], [aria-label*="Back" i], [aria-label*="返回"], button[data-dismiss]');
                        if (closeBtn) {
                            var afterRect = visibleOverlay.getBoundingClientRect();
                            var afterStyle = window.getComputedStyle(visibleOverlay);
                            if (afterStyle.display !== 'none' && afterRect.width > 10) {
                                closeBtn.click();
                            }
                        }
                        return 'CLOSED';
                    }
                } catch (e) {}
                return 'NONE';
            })();
            """.trimIndent()
        ) { result ->
            if (resolved.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(fallbackRunnable)
                if (result != null && result.contains("CLOSED")) {
                    return@evaluateJavascriptSafely
                }
                proceedWebHistoryOrRootBack()
            }
        }
    }

    private fun proceedWebHistoryOrRootBack() {
        if (navigateWebHistoryBackSafely()) {
            return
        }
        handleRootDoubleBackExit()
    }

    private fun navigateWebHistoryBackSafely(): Boolean {
        if (!webView.canGoBack()) return false
        val currentUrl = webView.url.orEmpty()
        val isCurrentlyOnAuthPage = currentUrl.contains("accounts.google.com") ||
            currentUrl.contains("/signin/") ||
            currentUrl.contains("/oauth")

        if (isCurrentlyOnAuthPage) {
            webView.goBack()
            return true
        }

        val history = webView.copyBackForwardList()
        val curIdx = history.currentIndex
        for (idx in (curIdx - 1) downTo 0) {
            val candidateUrl = history.getItemAtIndex(idx)?.url.orEmpty()
            if (candidateUrl.isBlank() || candidateUrl == "about:blank" || isLocalBridgePageUrl(candidateUrl)) continue
            val isAuthRedirect = candidateUrl.contains("accounts.google.com") ||
                candidateUrl.contains("/signin/") ||
                candidateUrl.contains("/oauth")
            if (!isAuthRedirect) {
                val steps = idx - curIdx
                if (webView.canGoBackOrForward(steps)) {
                    webView.goBackOrForward(steps)
                    return true
                }
            }
        }
        return false
    }

    private fun handleRootDoubleBackExit() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRootBackElapsedMs <= DOUBLE_BACK_EXIT_WINDOW_MS) {
            lastRootBackElapsedMs = 0L
            exitHintToast?.cancel()
            moveTaskToBack(true)
        } else {
            lastRootBackElapsedMs = now
            exitHintToast?.cancel()
            exitHintToast = Toast.makeText(
                this,
                "再按一次返回桌面",
                Toast.LENGTH_SHORT
            ).also { it.show() }
        }
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            backLongPressHandled = true
            showSessionConfigDialog(isFirstLaunch = false)
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event?.repeatCount == 0) {
                backLongPressHandled = false
                event.startTracking()
            }
            return true
        } else if (keyCode == KeyEvent.KEYCODE_MENU) {
            showSessionConfigDialog(isFirstLaunch = false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val wasCanceled = event?.isCanceled == true
            if (!backLongPressHandled && !wasCanceled) {
                dispatchSmartBackUnified()
            }
            backLongPressHandled = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
