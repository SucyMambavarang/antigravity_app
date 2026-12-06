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
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainActivity : ComponentActivity() {

    companion object {
        private const val PREFS_NAME = "antigravity_prefs"
        // Strictly preserved across upgrades so Google Cloud login state & account URL never reset
        private const val KEY_SESSION_URL = "session_target_url"
        private const val KEY_LAST_ACTIVE_URL = "session_last_active_url"
        private const val KEY_LOCAL_URL = "local_bridge_target_url"
        private const val KEY_CONNECTION_MODE = "connection_routing_mode"
        private const val KEY_KEEPALIVE_ENABLED = "keepalive_forever_enabled"
        private const val KEY_FAST_IMAGE_UPLOAD = "fast_image_upload_enabled"
        private const val KEY_SHOW_HUD_PILL = "show_channel_hud_pill"
        private const val KEY_BATTERY_PROMPT_SHOWN = "battery_whitelist_prompted"

        const val MODE_CLOUD = "CLOUD"
        const val MODE_AUTO = "AUTO"
        const val MODE_LOCAL = "LOCAL"

        private const val DEFAULT_TEMPLATE_URL = "https://antigravity.google.com"
        private const val DEFAULT_LOCAL_URL = "http://192.168.8.101:8765"
        private const val SPLASH_FALLBACK_TIMEOUT_MS = 3500L
        private const val SPLASH_FADE_DURATION_MS = 260L
        private const val DOUBLE_BACK_EXIT_WINDOW_MS = 2000L
        private const val BACK_DEBOUNCE_MS = 120L
        private const val HUD_POLL_INTERVAL_MS = 6500L

        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.135 Mobile Safari/537.36"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: PersistentWebView
    private var channelHudPill: TextView? = null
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

    @Volatile
    private var latestDetectedLocalBridge: DiscoveredEndpoint? = null

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false

    private val splashTimeoutRunnable = Runnable {
        dismissSplashOverlay()
    }

    private val hudRefreshRunnable = object : Runnable {
        override fun run() {
            refreshChannelHudTelemetry()
            mainHandler.postDelayed(this, HUD_POLL_INTERVAL_MS)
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
                    warmUpActiveConnection()
                    refreshChannelHudTelemetry()
                } catch (_: Exception) {}
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                mainHandler.post {
                    if (!::webView.isInitialized) return@post
                    try {
                        webView.setNetworkAvailable(true)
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

        val hud = createDraggableChannelHud()
        channelHudPill = hud
        rootContainer.addView(hud)
        updateHudVisibility()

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
        mainHandler.postDelayed(hudRefreshRunnable, 1200L)

        if (savedInstanceState != null) {
            val restored = webView.restoreState(savedInstanceState)
            if (restored == null) {
                routeAndLoadByMode(allowFirstLaunchDialog = true)
            }
        } else {
            routeAndLoadByMode(allowFirstLaunchDialog = true)
        }
    }

    /**
     * Draggable floating mini capsule showing the exact active communication street ("通讯街道"),
     * live RTT latency, and instant 1-tap access to switch between Local Direct (<2ms) and Cloud.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun createDraggableChannelHud(): TextView {
        val density = resources.displayMetrics.density
        val pill = TextView(this).apply {
            text = "🧭 检测通讯街道中..."
            textSize = 11f
            setTextColor(Color.parseColor("#F8FAFC"))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            elevation = dp(8).toFloat()
            background = buildHudPillBackground("#38BDF8")
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(38)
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

    private fun buildHudPillBackground(strokeHex: String): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(Color.parseColor("#D90F172A"))
            cornerRadius = 999 * density
            setStroke((1.2f * density).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }
    }

    private fun updateHudVisibility() {
        channelHudPill?.visibility = if (isHudPillEnabled()) View.VISIBLE else View.GONE
    }

    private fun refreshChannelHudTelemetry() {
        if (!::webView.isInitialized) return
        val currentUrl = webView.url?.takeIf { it.startsWith("http") }
            ?: (if (getConnectionMode() == MODE_LOCAL) getSavedLocalUrl() else (getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL))

        val savedLocal = getSavedLocalUrl()
        val appCtx = applicationContext

        ioExecutor.execute {
            val activeRtt = measureUrlHeadRttSync(currentUrl)
            val localProbe = LocalDiscoveryManager.probePreferredLocalUrl(appCtx, savedLocal)
            latestDetectedLocalBridge = localProbe

            mainHandler.post {
                val pill = channelHudPill ?: return@post
                val host = try { URL(currentUrl).host.lowercase() } catch (_: Exception) { "" }
                val isCurrentlyLocal = LocalDiscoveryManager.isPrivateOrLocalHost(host)

                if (isCurrentlyLocal) {
                    val tag = when {
                        host == "127.0.0.1" || host == "localhost" -> "🔌 USB直连街道"
                        host.startsWith("192.168.") -> "🖥️ 局域网街道 ($host)"
                        else -> "🛡️ 组网街道 ($host)"
                    }
                    if (activeRtt != null) {
                        pill.text = "🟢 $tag · ${activeRtt}ms"
                        pill.background = buildHudPillBackground("#22C55E")
                    } else {
                        pill.text = "🔴 $tag · 未连通(点此切换)"
                        pill.background = buildHudPillBackground("#EF4444")
                    }
                } else {
                    val rttText = if (activeRtt != null) "${activeRtt}ms" else "测速中"
                    when {
                        localProbe != null && !localProbe.blockedByVpnTun -> {
                            pill.text = "🔵 ☁️ 云端外网 $rttText | ⚡本地已通(点我秒切)"
                            pill.background = buildHudPillBackground("#FACC15")
                        }
                        localProbe != null && localProbe.blockedByVpnTun -> {
                            pill.text = "🟡 ☁️ 云端 $rttText | ⚠️梯子拦截了局域网"
                            pill.background = buildHudPillBackground("#F59E0B")
                        }
                        else -> {
                            pill.text = "🔵 ☁️ 云端外网街道 · $rttText"
                            pill.background = buildHudPillBackground("#38BDF8")
                        }
                    }
                }
            }
        }
    }

    private fun measureUrlHeadRttSync(targetUrl: String): Long? {
        var conn: HttpURLConnection? = null
        return try {
            val parsed = URL(targetUrl)
            val port = if (parsed.port != -1) parsed.port else parsed.defaultPort
            val probeUrl = URL(parsed.protocol, parsed.host, port, "/favicon.ico")
            val isLocal = LocalDiscoveryManager.isPrivateOrLocalHost(parsed.host)
            val t0 = SystemClock.elapsedRealtime()
            conn = ((if (isLocal) probeUrl.openConnection(java.net.Proxy.NO_PROXY) else probeUrl.openConnection())
                as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = if (isLocal) 800 else 3500
                readTimeout = if (isLocal) 800 else 3500
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", CHROME_UA)
            }
            conn.responseCode
            (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {}
        }
    }

    private fun routeAndLoadByMode(allowFirstLaunchDialog: Boolean) {
        when (getConnectionMode()) {
            MODE_LOCAL -> {
                val localTarget = getSavedLocalUrl()
                val appCtx = applicationContext
                ioExecutor.execute {
                    val usbOrSaved = LocalDiscoveryManager.probePreferredLocalUrl(appCtx, localTarget)
                    val chosen = if (usbOrSaved != null && !usbOrSaved.blockedByVpnTun) {
                        saveLocalUrl(usbOrSaved.url)
                        usbOrSaved.url
                    } else {
                        localTarget
                    }
                    mainHandler.post {
                        webView.loadUrl(chosen)
                        refreshChannelHudTelemetry()
                    }
                }
            }
            MODE_AUTO -> {
                val localTarget = getSavedLocalUrl()
                val cloudFallback = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
                val appCtx = applicationContext
                ioExecutor.execute {
                    val hit = LocalDiscoveryManager.probePreferredLocalUrl(appCtx, localTarget)
                    mainHandler.post {
                        if (hit != null && !hit.blockedByVpnTun) {
                            saveLocalUrl(hit.url)
                            Toast.makeText(
                                this@MainActivity,
                                "🟢 已走本地极速街道: ${hit.label}",
                                Toast.LENGTH_SHORT
                            ).show()
                            webView.loadUrl(hit.url)
                        } else {
                            if (hit?.blockedByVpnTun == true) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "⚠️ 检测到本机在线但被手机梯子全局代理拦截，已暂走云端（请在代理开启绕过局域网）",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            saveSessionUrl(cloudFallback)
                            webView.loadUrl(cloudFallback)
                        }
                        refreshChannelHudTelemetry()
                    }
                }
            }
            else -> {
                val savedCloudUrl = getSavedSessionUrl()
                if (!savedCloudUrl.isNullOrBlank()) {
                    webView.loadUrl(savedCloudUrl)
                    refreshChannelHudTelemetry()
                } else if (allowFirstLaunchDialog) {
                    dismissSplashOverlay(immediate = true)
                    showSessionConfigDialog(isFirstLaunch = true)
                } else {
                    saveSessionUrl(DEFAULT_TEMPLATE_URL)
                    webView.loadUrl(DEFAULT_TEMPLATE_URL)
                    refreshChannelHudTelemetry()
                }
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

    private fun getConnectionMode(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_CONNECTION_MODE, MODE_CLOUD) ?: MODE_CLOUD
    }

    private fun saveConnectionMode(mode: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CONNECTION_MODE, mode).apply()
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
        updateHudVisibility()
    }

    private fun persistNavigatedUrl(currentUrl: String?) {
        val url = currentUrl ?: return
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        if (url.contains("/signin/") || url.contains("/oauth") || url.contains("accounts.google.com")) {
            return
        }

        saveLastActiveUrl(url)

        if (url.startsWith("https://antigravity.google.com")) {
            val baseAccountUrl = if (url.contains("/u/")) {
                val match = Regex("""(https://antigravity\.google\.com/u/\d+/)""").find(url)
                match?.value ?: DEFAULT_TEMPLATE_URL
            } else {
                DEFAULT_TEMPLATE_URL
            }
            saveSessionUrl(baseAccountUrl)
        }
    }

    private fun showHttpBasicAuthDialog(handler: HttpAuthHandler, host: String, realm: String) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val density = resources.displayMetrics.density
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 14 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
            }
        }

        card.addView(TextView(this).apply {
            text = "本地服务身份验证 ($host)"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            setPadding(0, 0, 0, dp(10))
        })

        val userEdit = EditText(this).apply {
            hint = "用户名"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
            }
        }
        card.addView(userEdit)

        val passEdit = EditText(this).apply {
            hint = "密码 / Token ($realm)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(14) }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
            }
        }
        card.addView(passEdit)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(Button(this).apply {
            text = "取消"
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                handler.cancel()
                dialog.dismiss()
            }
        })
        btnRow.addView(Button(this).apply {
            text = "登录"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = 8 * density
            }
            setOnClickListener {
                handler.proceed(userEdit.text.toString(), passEdit.text.toString())
                dialog.dismiss()
            }
        })
        card.addView(btnRow)

        dialog.setOnCancelListener { handler.cancel() }
        dialog.setContentView(card)
        dialog.show()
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
            text = "🧭 通讯街道诊断与切换中心"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        card.addView(titleView)

        val liveCurrentUrl = (if (::webView.isInitialized) webView.url else null)
            ?.takeIf { it.startsWith("http") }
            ?: if (getConnectionMode() == MODE_LOCAL) getSavedLocalUrl() else (getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL)

        val streetCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1120"))
                cornerRadius = 10 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
            }
        }

        val currentStreetText = TextView(context).apply {
            text = "当前正在走的街道: ${LocalDiscoveryManager.classifyChannelStreet(liveCurrentUrl)}\n正在测速与自检本地电脑通道..."
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            setLineSpacing(0f, 1.28f)
        }
        streetCard.addView(currentStreetText)

        val quickSwitchActionBtn = TextView(context).apply {
            visibility = View.GONE
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        streetCard.addView(quickSwitchActionBtn)
        card.addView(streetCard)

        val appCtx = applicationContext
        val savedLocalSnap = getSavedLocalUrl()
        ioExecutor.execute {
            val activeRtt = measureUrlHeadRttSync(liveCurrentUrl)
            val localBridge = LocalDiscoveryManager.probePreferredLocalUrl(appCtx, savedLocalSnap)
            latestDetectedLocalBridge = localBridge

            mainHandler.post {
                if (!dialog.isShowing) return@post
                val streetDesc = LocalDiscoveryManager.classifyChannelStreet(liveCurrentUrl)
                val rttStr = if (activeRtt != null) "${activeRtt} ms" else "超时不可达"
                val curHost = try { URL(liveCurrentUrl).host.lowercase() } catch (_: Exception) { "" }
                val onLocalNow = LocalDiscoveryManager.isPrivateOrLocalHost(curHost)

                if (onLocalNow) {
                    currentStreetText.text =
                        "✅ 当前街道: $streetDesc\n📡 实时往返延迟: $rttStr（纯内网物理直连，零外网中转）"
                    quickSwitchActionBtn.visibility = View.VISIBLE
                    quickSwitchActionBtn.text = "☁️ 点此一键切回「谷歌云端原版界面」（保留登录态）"
                    quickSwitchActionBtn.setTextColor(Color.WHITE)
                    quickSwitchActionBtn.background = GradientDrawable().apply {
                        setColor(Color.parseColor("#0284C7"))
                        cornerRadius = 8 * density
                    }
                    quickSwitchActionBtn.setOnClickListener {
                        saveConnectionMode(MODE_CLOUD)
                        val cloudTarget = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
                        dialog.dismiss()
                        webView.loadUrl(cloudTarget)
                        refreshChannelHudTelemetry()
                        applyImmersiveFullScreen()
                    }
                } else {
                    when {
                        localBridge != null && !localBridge.blockedByVpnTun -> {
                            currentStreetText.text =
                                "🔵 当前街道: $streetDesc（延迟 $rttStr，会话需绕行美国中转）\n🟢 本地通道检测成功: ${localBridge.label} 已就绪！"
                            quickSwitchActionBtn.visibility = View.VISIBLE
                            quickSwitchActionBtn.text = "⚡ 一键切到「本地极速直连街道」（<10ms 秒开 20MB 大会话）"
                            quickSwitchActionBtn.setTextColor(Color.parseColor("#052E16"))
                            quickSwitchActionBtn.background = GradientDrawable().apply {
                                setColor(Color.parseColor("#4ADE80"))
                                cornerRadius = 8 * density
                            }
                            quickSwitchActionBtn.setOnClickListener {
                                saveLocalUrl(localBridge.url)
                                saveConnectionMode(MODE_AUTO)
                                dialog.dismiss()
                                webView.loadUrl(localBridge.url)
                                refreshChannelHudTelemetry()
                                applyImmersiveFullScreen()
                            }
                        }
                        localBridge != null && localBridge.blockedByVpnTun -> {
                            currentStreetText.text =
                                "🔵 当前街道: $streetDesc（延迟 $rttStr）\n⚠️ 物理 Wi-Fi 已通电脑 (${localBridge.url} · ${localBridge.rttMs}ms)，但被手机梯子全局代理拦截！请在 Clash/v2ray 开启「绕过局域网 (Bypass LAN)」即可秒连！"
                            quickSwitchActionBtn.visibility = View.GONE
                        }
                        else -> {
                            currentStreetText.text =
                                "🔵 当前街道: $streetDesc（延迟 $rttStr）\n⚪ 本地直连状态: 未检测到本机桥接（请确认同 Wi-Fi / 组网且电脑运行了 start_local_bridge.bat）"
                            quickSwitchActionBtn.visibility = View.GONE
                        }
                    }
                }
            }
        }

        // Mode Selector Pills: CLOUD / AUTO / LOCAL
        var selectedMode = getConnectionMode()
        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val cloudInputLabel = TextView(context).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(4))
        }

        val urlInputEdit = EditText(context).apply {
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13.5f
            maxLines = 2
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
            }
        }

        val localScanSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(6) }
        }

        val discoveredListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val scanLocalBtn = TextView(context).apply {
            text = "🔍 手动全网段扫描 USB & 局域网/组网电脑 (8765)"
            textSize = 12.5f
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#16A34A"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { btn ->
                (btn as TextView).text = "⏳ 正在发送 UDP 广播并扫描 USB / 内网..."
                discoveredListContainer.removeAllViews()
                val draftLocal = if (selectedMode != MODE_CLOUD) urlInputEdit.text.toString() else getSavedLocalUrl()
                ioExecutor.execute {
                    val found = LocalDiscoveryManager.scanAllLocalEndpoints(appCtx, draftLocal)
                    mainHandler.post {
                        if (!dialog.isShowing) return@post
                        btn.text = "🔍 重新扫描 USB & 局域网/组网电脑 (发现 ${found.size} 个通道)"
                        discoveredListContainer.removeAllViews()
                        if (found.isEmpty()) {
                            discoveredListContainer.addView(TextView(context).apply {
                                text = "未扫到在线桥接通道：请确认手机与电脑在同一 Wi-Fi / 组网，且电脑已启动 start_local_bridge.bat"
                                textSize = 11.5f
                                setTextColor(Color.parseColor("#F87171"))
                                setPadding(dp(4), dp(6), dp(4), dp(4))
                            })
                        } else {
                            for (ep in found) {
                                discoveredListContainer.addView(TextView(context).apply {
                                    val actionHint = if (ep.blockedByVpnTun) "[需在梯子开启绕过局域网]" else "[点击立即走此街道]"
                                    text = "${ep.label}\n${ep.url}  $actionHint"
                                    textSize = 12f
                                    setTextColor(Color.parseColor(if (ep.blockedByVpnTun) "#FCD34D" else "#E2E8F0"))
                                    setPadding(dp(10), dp(8), dp(10), dp(8))
                                    layoutParams = LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT
                                    ).apply { topMargin = dp(6) }
                                    background = GradientDrawable().apply {
                                        setColor(Color.parseColor("#0B1120"))
                                        cornerRadius = 8 * density
                                        setStroke(
                                            (1 * density).toInt().coerceAtLeast(1),
                                            Color.parseColor(if (ep.blockedByVpnTun) "#D97706" else "#2563EB")
                                        )
                                    }
                                    setOnClickListener {
                                        saveLocalUrl(ep.url)
                                        if (selectedMode == MODE_CLOUD) {
                                            selectedMode = MODE_AUTO
                                        }
                                        saveConnectionMode(selectedMode)
                                        dialog.dismiss()
                                        webView.loadUrl(ep.url)
                                        refreshChannelHudTelemetry()
                                        applyImmersiveFullScreen()
                                    }
                                })
                            }
                        }
                    }
                }
            }
        }
        localScanSection.addView(scanLocalBtn)
        localScanSection.addView(discoveredListContainer)

        val modeButtons = ArrayList<Pair<String, TextView>>()

        fun syncModeUi() {
            for ((m, tv) in modeButtons) {
                val active = (m == selectedMode)
                tv.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#94A3B8"))
                tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                tv.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (active) "#2563EB" else "#0F172A"))
                    cornerRadius = 8 * density
                    setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor(if (active) "#3B82F6" else "#334155"))
                }
            }

            if (selectedMode == MODE_CLOUD) {
                cloudInputLabel.text = "☁️ 云端工作区地址（保留全部谷歌登录态）"
                urlInputEdit.hint = "https://antigravity.google.com"
                val cloudUrl = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
                urlInputEdit.setText(cloudUrl)
                urlInputEdit.setSelection(cloudUrl.length)
            } else {
                cloudInputLabel.text = if (selectedMode == MODE_AUTO) {
                    "⚡ 智能自动首选本地地址（USB优先 → 局域网广播发现 → 离线回退云端）"
                } else {
                    "🔌 强制本地直连地址（http://192.168.8.101:8765 或 10.81.0.10:8765）"
                }
                urlInputEdit.hint = "http://192.168.8.101:8765"
                val locUrl = getSavedLocalUrl()
                urlInputEdit.setText(locUrl)
                urlInputEdit.setSelection(locUrl.length)
            }
        }

        fun addModeTab(modeKey: String, title: String) {
            val tv = TextView(context).apply {
                text = title
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(9), dp(6), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedMode = modeKey
                    syncModeUi()
                }
            }
            modeButtons.add(modeKey to tv)
            modeRow.addView(tv)
        }

        addModeTab(MODE_CLOUD, "☁️ 云端")
        addModeTab(MODE_AUTO, "⚡ 自动切流")
        addModeTab(MODE_LOCAL, "🔌 本地直连")

        card.addView(modeRow)
        card.addView(cloudInputLabel)
        card.addView(urlInputEdit)
        card.addView(localScanSection)
        syncModeUi()

        val optionsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(8))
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
                    if (isHudPillEnabled()) "🧭 右上角实时通讯街道悬浮胶囊: 显示中 (可自由拖动)"
                    else "🧭 右上角实时通讯街道悬浮胶囊: 已隐藏"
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

        val switchAccountBtn = TextView(context).apply {
            text = "🔄 切换谷歌云端账号 (Switch Google Account)"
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
                saveConnectionMode(MODE_CLOUD)
                val chooserUrl = "https://accounts.google.com/AccountChooser?continue=https://antigravity.google.com/"
                saveSessionUrl(DEFAULT_TEMPLATE_URL)
                webView.loadUrl(chooserUrl)
                refreshChannelHudTelemetry()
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

        val connectBtn = Button(context).apply {
            text = "应用并切换街道"
            setTextColor(Color.WHITE)
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = 8 * density
            }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                val rawInput = urlInputEdit.text.toString().trim()
                saveConnectionMode(selectedMode)

                if (selectedMode == MODE_CLOUD) {
                    val cloudUrl = when {
                        rawInput.isEmpty() -> DEFAULT_TEMPLATE_URL
                        !rawInput.startsWith("http://") && !rawInput.startsWith("https://") -> "https://$rawInput"
                        else -> rawInput
                    }
                    saveSessionUrl(cloudUrl)
                    saveLastActiveUrl(cloudUrl)
                    dialog.dismiss()
                    webView.loadUrl(cloudUrl)
                    refreshChannelHudTelemetry()
                } else {
                    val locUrl = when {
                        rawInput.isEmpty() -> DEFAULT_LOCAL_URL
                        !rawInput.startsWith("http://") && !rawInput.startsWith("https://") -> "http://$rawInput"
                        else -> rawInput
                    }
                    saveLocalUrl(locUrl)
                    dialog.dismiss()
                    routeAndLoadByMode(allowFirstLaunchDialog = false)
                }
                applyImmersiveFullScreen()
            }
        }
        buttonRow.addView(connectBtn)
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
                (displayMetrics.widthPixels * 0.94).toInt(),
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
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                WebSubresourceCache.maybeServeStaticAsset(applicationContext, request)?.let { return it }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                refreshChannelHudTelemetry()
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
                refreshChannelHudTelemetry()

                view?.evaluateJavascript(
                    """
                    (function() {
                        try {
                            if (!document.getElementById('__agy_mobile_style') && document.head) {
                                var style = document.createElement('style');
                                style.id = '__agy_mobile_style';
                                style.textContent = '::-webkit-scrollbar { display: none !important; }';
                                document.head.appendChild(style);

                                if (window.location.hostname.indexOf('google.com') !== -1) {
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

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                if (handler != null) {
                    showHttpBasicAuthDialog(handler, host ?: "Local", realm ?: "Restricted")
                } else {
                    super.onReceivedHttpAuthRequest(view, null, host, realm)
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
                    val failedUrl = request.url?.toString().orEmpty()
                    val failedHost = request.url?.host
                    if (getConnectionMode() == MODE_AUTO && LocalDiscoveryManager.isPrivateOrLocalHost(failedHost)) {
                        val cloudFallback = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
                        if (!failedUrl.startsWith("https://antigravity.google.com")) {
                            Toast.makeText(
                                this@MainActivity,
                                "本地通道离线，已自动无缝切回云端街道",
                                Toast.LENGTH_SHORT
                            ).show()
                            view?.loadUrl(cloudFallback)
                            return
                        }
                    }
                    refreshChannelHudTelemetry()
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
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
                    if (LocalDiscoveryManager.isPrivateOrLocalHost(originHost) ||
                        originHost?.endsWith("google.com") == true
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
            val restoreTarget = getLastActiveUrl() ?: getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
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
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
            warmUpActiveConnection()
            refreshChannelHudTelemetry()
        }
        mainHandler.removeCallbacks(hudRefreshRunnable)
        mainHandler.postDelayed(hudRefreshRunnable, HUD_POLL_INTERVAL_MS)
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
            if (candidateUrl.isBlank() || candidateUrl == "about:blank") continue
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
                "再按一次返回桌面（点右上角街道胶囊或三指轻点切通道）",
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
