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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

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

        private const val DEFAULT_TEMPLATE_URL = "https://antigravity.google.com"
        private const val DEFAULT_LOCAL_URL = "http://192.168.8.101:8765"
        private const val SPLASH_FALLBACK_TIMEOUT_MS = 3500L
        private const val SPLASH_FADE_DURATION_MS = 260L
        private const val DOUBLE_BACK_EXIT_WINDOW_MS = 2000L
        private const val BACK_DEBOUNCE_MS = 120L
        private const val LINK_MONITOR_INTERVAL_MS = 3000L

        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.135 Mobile Safari/537.36"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: PersistentWebView
    private var linkStatusBadge: TextView? = null
    private var splashOverlay: FrameLayout? = null
    private var customFullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var splashAnimators: MutableList<Animator> = mutableListOf()
    private var splashDismissed = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var backLongPressHandled = false
    private var lastBackDispatchElapsedMs = 0L
    private var lastRootBackElapsedMs = 0L
    private var exitHintToast: Toast? = null
    private var activeConfigDialog: Dialog? = null

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false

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
            mainHandler.postDelayed(this, LINK_MONITOR_INTERVAL_MS)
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
        ioExecutor.execute {
            val optimized = ImageUploadOptimizer.optimizeUrisIfNeeded(
                applicationContext,
                capturedUris,
                compressEnabled
            )
            val compressedCount = optimized.indices.count { optimized[it] != capturedUris[it] }
            mainHandler.post {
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

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                if (!::webView.isInitialized) return@post
                try {
                    webView.setNetworkAvailable(true)
                    pollAndApplySeamlessLink()
                    warmUpActiveConnection()
                } catch (_: Exception) {}
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                pollAndApplySeamlessLink()
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                mainHandler.post {
                    if (!::webView.isInitialized) return@post
                    try {
                        webView.setNetworkAvailable(true)
                        pollAndApplySeamlessLink()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun isDarkMode(): Boolean {
        val nightModeFlags = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightModeFlags == Configuration.UI_MODE_NIGHT_YES
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Start seamless local loopback multiplexer BEFORE WebView initializes
        LocalChannelMultiplexer.ensureStarted(applicationContext)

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

        val badge = createTopRightLinkBadge()
        linkStatusBadge = badge
        rootContainer.addView(badge)
        updateBadgeVisibility()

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
        pollAndApplySeamlessLink()
        mainHandler.postDelayed(linkMonitorRunnable, LINK_MONITOR_INTERVAL_MS)

        // Always load the 100% original official Antigravity web UI (preserving user's /u/X/ login)
        val initialOfficialUrl = getCleanOfficialPortalUrl()
        if (savedInstanceState != null) {
            val restored = webView.restoreState(savedInstanceState)
            val currentRestoredUrl = webView.url.orEmpty()
            if (restored == null || isLocalBridgePageUrl(currentRestoredUrl)) {
                webView.loadUrl(initialOfficialUrl)
            }
        } else {
            webView.loadUrl(initialOfficialUrl)
        }
    }

    private fun isLocalBridgePageUrl(url: String): Boolean {
        return url.contains(":8765") || url.startsWith("http://127.0.0.1") || url.startsWith("http://192.168.")
    }

    private fun getCleanOfficialPortalUrl(): String {
        val lockedIdx = getLockedAccountIndex()
        if (lockedIdx != null && lockedIdx >= 0) {
            return buildAccountPortalUrl(lockedIdx)
        }
        val saved = getSavedSessionUrl()
        if (!saved.isNullOrBlank() && !isLocalBridgePageUrl(saved)) {
            extractAccountIndexFromUrl(saved)?.let { idx ->
                saveLockedAccountIndex(idx)
                return buildAccountPortalUrl(idx)
            }
            return saved
        }
        saveSessionUrl(DEFAULT_TEMPLATE_URL)
        return DEFAULT_TEMPLATE_URL
    }

    private fun buildAccountPortalUrl(index: Int): String {
        return "https://antigravity.google.com/u/$index/"
    }

    private fun getLockedAccountIndex(): Int? {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_ACCOUNT_USER_INDEX)) return null
        val v = prefs.getInt(KEY_ACCOUNT_USER_INDEX, -1)
        return if (v >= 0) v else null
    }

    private fun saveLockedAccountIndex(index: Int) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(KEY_ACCOUNT_USER_INDEX, index)
            .putString(KEY_SESSION_URL, buildAccountPortalUrl(index))
            .apply()
    }

    private fun extractAccountIndexFromUrl(url: String?): Int? {
        if (url.isNullOrBlank()) return null
        // Match /u/0, /u/6/, etc. (with OR without trailing slash!)
        Regex("""/u/(\d+)(?:/|$|\?|#)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it
        }
        // Match ?authuser=6 or &authuser=6
        Regex("""[?&]authuser=(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it
        }
        return null
    }

    /**
     * Compact, sleek top-right status badge showing Wired / Wireless / Cloud link state in real time.
     * Supports smooth dragging if user wants to reposition, and tap to open settings.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun createTopRightLinkBadge(): TextView {
        val pill = TextView(this).apply {
            text = "🔵 检测链路..."
            textSize = 10.5f
            setTextColor(Color.parseColor("#F8FAFC"))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            elevation = dp(8).toFloat()
            alpha = 0.92f
            background = buildBadgeBackground("#38BDF8")
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(34)
                marginEnd = dp(10)
            }
        }

        var downRawX = 0f
        var downRawY = 0f
        var startTransX = 0f
        var startTransY = 0f
        var dragging = false
        val touchSlop = dp(8)

        pill.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTransX = v.translationX
                    startTransY = v.translationY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        v.translationX = startTransX + dx
                        v.translationY = startTransY + dy
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        showSessionConfigDialog(isFirstLaunch = false)
                    }
                    true
                }
                else -> false
            }
        }

        return pill
    }

    private fun buildBadgeBackground(strokeHex: String): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(Color.parseColor("#CC0F172A"))
            cornerRadius = 999 * density
            setStroke((1.1f * density).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }
    }

    private fun updateBadgeVisibility() {
        linkStatusBadge?.visibility = if (isHudPillEnabled()) View.VISIBLE else View.GONE
    }

    private fun pollAndApplySeamlessLink() {
        val savedLanHint = getSavedLocalUrl()
        val appCtx = applicationContext

        ioExecutor.execute {
            val snap = LocalChannelMultiplexer.refreshLinkStateSync(appCtx, savedLanHint)
            if ((snap.kind == LinkKind.WIRELESS || snap.kind == LinkKind.REMOTE_LAN) &&
                snap.endpointHost.isNotBlank()
            ) {
                saveLocalUrl("http://${snap.endpointHost}:8765")
            }

            mainHandler.post {
                renderLinkBadge(snap)
            }
        }
    }

    private fun formatCompactTraffic(snap: LinkSnapshot): String {
        val bps = snap.speedBps
        return when {
            bps >= 1024 * 1024 -> String.format(" · %.1fMB/s", bps / 1048576.0)
            bps >= 2048 -> " · ${bps / 1024}KB/s"
            snap.activeTunnels > 0 -> " · ${snap.activeTunnels}路"
            else -> ""
        }
    }

    private fun renderLinkBadge(snap: LinkSnapshot) {
        val badge = linkStatusBadge ?: return
        val rttPart = snap.rttMs?.let { " ${it}ms" } ?: ""
        val trafficPart = formatCompactTraffic(snap)
        when (snap.kind) {
            LinkKind.WIRED -> {
                badge.text = "🟢 有线$rttPart$trafficPart"
                badge.background = buildBadgeBackground("#22C55E")
            }
            LinkKind.WIRELESS -> {
                badge.text = "🟢 无线$rttPart$trafficPart"
                badge.background = buildBadgeBackground("#22C55E")
            }
            LinkKind.REMOTE_LAN -> {
                badge.text = "🟢 组网$rttPart$trafficPart"
                badge.background = buildBadgeBackground("#10B981")
            }
            LinkKind.CLOUD -> {
                badge.text = "🔵 云端直连$trafficPart"
                badge.background = buildBadgeBackground("#38BDF8")
            }
            LinkKind.OFFLINE -> {
                badge.text = "🔴 网络断开"
                badge.background = buildBadgeBackground("#EF4444")
            }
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
            if (!networkCallbackRegistered) {
                cm.registerDefaultNetworkCallback(networkCallback)
                networkCallbackRegistered = true
            }
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkWatcher() {
        try {
            if (networkCallbackRegistered) {
                connectivityManager?.unregisterNetworkCallback(networkCallback)
                networkCallbackRegistered = false
            }
        } catch (_: Exception) {}
    }

    private fun bindKeepAliveHeartbeat() {
        KeepAliveService.heartbeatListener = {
            mainHandler.post {
                if (::webView.isInitialized && isKeepAliveEnabled()) {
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
        val current = webView.url ?: return
        if (!current.startsWith("http://") && !current.startsWith("https://")) return
        if (current.contains("accounts.google.com") || current.contains("/signin/")) return

        webView.evaluateJavascript(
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

    private fun flushCookiesAsync() {
        ioExecutor.execute {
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
                maybePromptBatteryWhitelistOnce()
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

        // Capture explicit /u/N or ?authuser=N even during Google AccountChooser handoff!
        if (url.contains("antigravity.google.com")) {
            extractAccountIndexFromUrl(url)?.let { idx ->
                saveLockedAccountIndex(idx)
            }
        }

        if (url.contains("/signin/") || url.contains("/oauth") || url.contains("accounts.google.com")) {
            return
        }

        saveLastActiveUrl(url)

        // IMPORTANT: Never overwrite KEY_SESSION_URL back to primary /u/0 when an internal SPA URL omits /u/!
        if (url.startsWith("https://antigravity.google.com")) {
            val explicitIdx = extractAccountIndexFromUrl(url)
            if (explicitIdx != null) {
                saveLockedAccountIndex(explicitIdx)
            } else if (getSavedSessionUrl().isNullOrBlank()) {
                saveSessionUrl(DEFAULT_TEMPLATE_URL)
            }
        }
    }

    private fun showSessionConfigDialog(isFirstLaunch: Boolean) {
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

        if (snap.kind == LinkKind.WIRED || snap.kind == LinkKind.WIRELESS || snap.kind == LinkKind.REMOTE_LAN) {
            card.addView(TextView(context).apply {
                text = "⚡ 15ms 秒看本机全部对话记录 (不绕美国谷歌)"
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#052E16"))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#4ADE80"))
                    cornerRadius = 9 * density
                }
                setOnClickListener {
                    dialog.dismiss()
                    LocalRecordsDialog.show(this@MainActivity)
                }
            })
        }

        val pcHostLabel = TextView(context).apply {
            text = "电脑端无线 IP（同 Wi-Fi 下支持 UDP 自动发现，也可手动指定）"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(4))
        }
        card.addView(pcHostLabel)

        val pcHostInput = EditText(context).apply {
            hint = "http://192.168.8.101:8765"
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
                    saveLockedAccountIndex(slotIdx)
                    val targetPortal = buildAccountPortalUrl(slotIdx)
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
                // Do NOT reset KEY_SESSION_URL to u/0 before choosing; let the chosen ?authuser=N update it!
                val chooserUrl = "https://accounts.google.com/AccountChooser?continue=https://antigravity.google.com/"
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
                    saveSessionUrl(DEFAULT_TEMPLATE_URL)
                    saveLastActiveUrl(DEFAULT_TEMPLATE_URL)
                    runOnUiThread {
                        webView.clearCache(true)
                        webView.loadUrl("https://accounts.google.com/AccountChooser?continue=https://antigravity.google.com/")
                        applyImmersiveFullScreen()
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

        targetWebView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                dismissSplashOverlay()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                persistNavigatedUrl(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                dismissSplashOverlay()
                persistNavigatedUrl(url)
                flushCookiesAsync()

                view?.evaluateJavascript(
                    """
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
                    """.trimIndent(),
                    null
                )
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
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    val urlStr = uri.toString()
                    // Capture explicit ?authuser=N from AccountChooser redirect and convert directly to /u/N/
                    if (uri.host?.equals("antigravity.google.com", ignoreCase = true) == true) {
                        val explicitAuthUser = uri.getQueryParameter("authuser")?.toIntOrNull()
                        if (explicitAuthUser != null) {
                            saveLockedAccountIndex(explicitAuthUser)
                            if (uri.path.isNullOrEmpty() || uri.path == "/") {
                                view?.loadUrl(buildAccountPortalUrl(explicitAuthUser))
                                return true
                            }
                        } else {
                            extractAccountIndexFromUrl(urlStr)?.let { idx ->
                                saveLockedAccountIndex(idx)
                            }
                            // Prevent bare root redirect ("https://antigravity.google.com/") from bouncing user back to primary /u/0/!
                            val lockedIdx = getLockedAccountIndex()
                            if (lockedIdx != null && lockedIdx > 0 &&
                                (uri.path.isNullOrEmpty() || uri.path == "/") &&
                                uri.query.isNullOrEmpty()
                            ) {
                                view?.loadUrl(buildAccountPortalUrl(lockedIdx))
                                return true
                            }
                        }
                    }
                    return false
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
        try {
            val restoreTarget = getLastActiveUrl()
                ?.takeIf { !isLocalBridgePageUrl(it) }
                ?: getCleanOfficialPortalUrl()
            val isDark = isDarkMode()
            val bgColor = if (isDark) Color.parseColor("#0F172A") else Color.parseColor("#FFFFFF")

            if (::webView.isInitialized) {
                try {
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
        stopSplashAnimations()
        try {
            fileUploadCallback?.onReceiveValue(null)
        } catch (_: Exception) {}
        fileUploadCallback = null
        flushCookiesAsync()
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

        if (!::webView.isInitialized) {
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

        webView.evaluateJavascript(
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
                    return@evaluateJavascript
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
