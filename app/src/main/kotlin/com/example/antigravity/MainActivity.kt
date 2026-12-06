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

class MainActivity : ComponentActivity() {

    companion object {
        private const val PREFS_NAME = "antigravity_prefs"
        // Preserved untouched across upgrades so Google login/account portal URL never resets
        private const val KEY_SESSION_URL = "session_target_url"
        private const val KEY_LAST_ACTIVE_URL = "session_last_active_url"
        private const val KEY_LOCAL_URL = "local_bridge_target_url"
        private const val KEY_CONNECTION_MODE = "connection_routing_mode"
        private const val KEY_KEEPALIVE_ENABLED = "keepalive_forever_enabled"
        private const val KEY_FAST_IMAGE_UPLOAD = "fast_image_upload_enabled"
        private const val KEY_BATTERY_PROMPT_SHOWN = "battery_whitelist_prompted"

        const val MODE_CLOUD = "CLOUD"
        const val MODE_AUTO = "AUTO"
        const val MODE_LOCAL = "LOCAL"

        private const val DEFAULT_TEMPLATE_URL = "https://antigravity.google.com"
        private const val DEFAULT_LOCAL_URL = "http://127.0.0.1:8765"
        private const val SPLASH_FALLBACK_TIMEOUT_MS = 3500L
        private const val SPLASH_FADE_DURATION_MS = 260L
        private const val DOUBLE_BACK_EXIT_WINDOW_MS = 2000L
        private const val BACK_DEBOUNCE_MS = 120L

        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.135 Mobile Safari/537.36"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: PersistentWebView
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
     * Routes connection according to selected mode (`CLOUD`, `AUTO`, `LOCAL`) while keeping
     * cloud cookies & session URL 100% isolated and preserved across mode switches and upgrades.
     */
    private fun routeAndLoadByMode(allowFirstLaunchDialog: Boolean) {
        when (getConnectionMode()) {
            MODE_LOCAL -> {
                val localTarget = getSavedLocalUrl()
                ioExecutor.execute {
                    val usbOrSaved = LocalDiscoveryManager.probePreferredLocalUrl(localTarget)
                    val chosen = usbOrSaved?.url ?: localTarget
                    mainHandler.post {
                        webView.loadUrl(chosen)
                    }
                }
            }
            MODE_AUTO -> {
                val localTarget = getSavedLocalUrl()
                val cloudFallback = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
                ioExecutor.execute {
                    val hit = LocalDiscoveryManager.probePreferredLocalUrl(localTarget)
                    mainHandler.post {
                        if (hit != null) {
                            Toast.makeText(
                                this@MainActivity,
                                "⚡ 已自动走本地直连: ${hit.label}",
                                Toast.LENGTH_SHORT
                            ).show()
                            webView.loadUrl(hit.url)
                        } else {
                            saveSessionUrl(cloudFallback)
                            webView.loadUrl(cloudFallback)
                        }
                    }
                }
            }
            else -> {
                val savedCloudUrl = getSavedSessionUrl()
                if (!savedCloudUrl.isNullOrBlank()) {
                    webView.loadUrl(savedCloudUrl)
                } else if (allowFirstLaunchDialog) {
                    dismissSplashOverlay(immediate = true)
                    showSessionConfigDialog(isFirstLaunch = true)
                } else {
                    saveSessionUrl(DEFAULT_TEMPLATE_URL)
                    webView.loadUrl(DEFAULT_TEMPLATE_URL)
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

    private fun persistNavigatedUrl(currentUrl: String?) {
        val url = currentUrl ?: return
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        if (url.contains("/signin/") || url.contains("/oauth") || url.contains("accounts.google.com")) {
            return
        }

        saveLastActiveUrl(url)

        // Only update KEY_SESSION_URL when navigating inside Google Cloud portal so Local mode never overwrites Cloud URL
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

    private fun probeTargetLatencyMs(targetUrl: String, onResult: (Long?) -> Unit) {
        ioExecutor.execute {
            var conn: HttpURLConnection? = null
            val rtt: Long? = try {
                val parsed = URL(targetUrl)
                val port = if (parsed.port != -1) parsed.port else parsed.defaultPort
                val probeUrl = URL(parsed.protocol, parsed.host, port, "/favicon.ico")
                val t0 = SystemClock.elapsedRealtime()
                conn = (probeUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 3500
                    readTimeout = 3500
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
            mainHandler.post { onResult(rtt) }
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
            setPadding(dp(20), dp(20), dp(20), dp(18))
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
            text = "Antigravity 连接与控制中心"
            textSize = 18.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        card.addView(titleView)

        val latencyStatusView = TextView(context).apply {
            text = "📡 正在检测当前活跃链路延迟..."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(6), 0, dp(12))
        }
        card.addView(latencyStatusView)

        val activeUrlForProbe = (if (::webView.isInitialized) webView.url else null)
            ?.takeIf { it.startsWith("http") }
            ?: if (getConnectionMode() == MODE_LOCAL) getSavedLocalUrl() else (getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL)

        probeTargetLatencyMs(activeUrlForProbe) { rtt ->
            if (!dialog.isShowing) return@probeTargetLatencyMs
            if (rtt != null) {
                val qualityColor = when {
                    rtt < 30L -> "#4ADE80"
                    rtt < 300L -> "#38BDF8"
                    rtt < 700L -> "#FACCEL".let { "#FACC15" }
                    else -> "#F87171"
                }
                latencyStatusView.setTextColor(Color.parseColor(qualityColor))
                latencyStatusView.text = "📡 当前通道 (${getConnectionMode()}) 握手延迟: ${rtt} ms · 切模式不丢云端登录态"
            } else {
                latencyStatusView.setTextColor(Color.parseColor("#F87171"))
                latencyStatusView.text = "⚠️ 当前目标不可达（可一键扫描本地电脑或切回云端）"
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
            text = "🔍 一键扫描 USB 极速通道 & 局域网/组网电脑 (8765)"
            textSize = 12.5f
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#16A34A"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { btn ->
                (btn as TextView).text = "⏳ 正在并发扫描 USB (127.0.0.1) 与内网网段..."
                discoveredListContainer.removeAllViews()
                val draftLocal = if (selectedMode != MODE_CLOUD) urlInputEdit.text.toString() else getSavedLocalUrl()
                ioExecutor.execute {
                    val found = LocalDiscoveryManager.scanAllLocalEndpoints(draftLocal)
                    mainHandler.post {
                        if (!dialog.isShowing) return@post
                        btn.text = "🔍 重新扫描 USB & 局域网/组网电脑 (发现 ${found.size} 台)"
                        discoveredListContainer.removeAllViews()
                        if (found.isEmpty()) {
                            discoveredListContainer.addView(TextView(context).apply {
                                text = "未扫到在线桥接端：请在电脑双击运行 pc_bridge/start_local_bridge.bat，或直接填写 IP:端口"
                                textSize = 11.5f
                                setTextColor(Color.parseColor("#F87171"))
                                setPadding(dp(4), dp(6), dp(4), dp(4))
                            })
                        } else {
                            for (ep in found) {
                                discoveredListContainer.addView(TextView(context).apply {
                                    text = "${ep.label}\n${ep.url}  [点击直连]"
                                    textSize = 12f
                                    setTextColor(Color.parseColor("#E2E8F0"))
                                    setPadding(dp(10), dp(8), dp(10), dp(8))
                                    layoutParams = LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT
                                    ).apply { topMargin = dp(6) }
                                    background = GradientDrawable().apply {
                                        setColor(Color.parseColor("#0B1120"))
                                        cornerRadius = 8 * density
                                        setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#2563EB"))
                                    }
                                    setOnClickListener {
                                        saveLocalUrl(ep.url)
                                        if (selectedMode == MODE_CLOUD) {
                                            selectedMode = MODE_LOCAL
                                        }
                                        saveConnectionMode(selectedMode)
                                        dialog.dismiss()
                                        webView.loadUrl(ep.url)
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
                cloudInputLabel.text = "☁️ 云端工作区地址（独立保存，保留全部谷歌 Cookie）"
                urlInputEdit.hint = "https://antigravity.google.com"
                val cloudUrl = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
                urlInputEdit.setText(cloudUrl)
                urlInputEdit.setSelection(cloudUrl.length)
                localScanSection.visibility = View.VISIBLE
            } else {
                cloudInputLabel.text = if (selectedMode == MODE_AUTO) {
                    "⚡ 智能自动首选本地地址（插线走 USB 127.0.0.1 → 局域网 → 离线自动回退云端）"
                } else {
                    "🔌 本地直连地址（支持 http://192.168.x.x:8765 / 10.x 异地组网 / USB 127.0.0.1:8765）"
                }
                urlInputEdit.hint = "http://192.168.8.101:8765"
                val locUrl = getSavedLocalUrl()
                urlInputEdit.setText(locUrl)
                urlInputEdit.setSelection(locUrl.length)
                localScanSection.visibility = View.VISIBLE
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
            setPadding(0, dp(6), 0, dp(10))
        }

        fun createToggleItem(
            labelProvider: () -> String,
            activeProvider: () -> Boolean,
            onToggle: () -> Unit
        ): TextView {
            return TextView(context).apply {
                textSize = 12.5f
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(7)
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
                    if (isKeepAliveEnabled()) "🛡️ 后台永久保活防刷新: 已开启 (前台服务+防冻结)"
                    else "🛡️ 后台永久保活防刷新: 已关闭"
                },
                activeProvider = { isKeepAliveEnabled() },
                onToggle = { setKeepAliveEnabled(!isKeepAliveEnabled()) }
            )
        )

        optionsBox.addView(
            createToggleItem(
                labelProvider = {
                    if (isIgnoringBatteryOptimizations()) "🔋 系统省电白名单: 已豁免 (无后台限制)"
                    else "🔋 系统省电白名单: 未开启 (点击一键加入防杀后台)"
                },
                activeProvider = { isIgnoringBatteryOptimizations() },
                onToggle = {
                    if (!isIgnoringBatteryOptimizations()) {
                        dialog.dismiss()
                        requestBatteryOptimizationExemption()
                    } else {
                        Toast.makeText(context, "当前已处于系统省电白名单中", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        )

        optionsBox.addView(
            createToggleItem(
                labelProvider = {
                    if (isFastImageUploadEnabled()) "⚡ 大图上传智能压缩加速: 已开启 (提速 20x)"
                    else "⚡ 大图上传智能压缩加速: 已关闭 (原图直传)"
                },
                activeProvider = { isFastImageUploadEnabled() },
                onToggle = { setFastImageUploadEnabled(!isFastImageUploadEnabled()) }
            )
        )

        val reconnectBtn = TextView(context).apply {
            text = "🚀 刷新底层连接池并无损重连 (不清除登录态)"
            textSize = 12.5f
            setTextColor(Color.parseColor("#FDE047"))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(7)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#CA8A04"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                webView.setNetworkAvailable(true)
                webView.reload()
                applyImmersiveFullScreen()
            }
        }
        optionsBox.addView(reconnectBtn)

        val switchAccountBtn = TextView(context).apply {
            text = "🔄 切换谷歌云端账号 (Switch Google Account)"
            textSize = 12.5f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(dp(12), dp(9), dp(12), dp(9))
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
            text = "应用并连接"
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
                (displayMetrics.widthPixels * 0.93).toInt(),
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

                                if (window.location.hostname.indexOf('google.com') !== -1) {
                                    var origins = [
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
                // Allow self-signed TLS strictly for private LAN / loopback / WireGuard / Tailscale IPs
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
                    // If AUTO mode local endpoint dropped offline, seamlessly fail over to Cloud
                    if (getConnectionMode() == MODE_AUTO && LocalDiscoveryManager.isPrivateOrLocalHost(failedHost)) {
                        val cloudFallback = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
                        if (!failedUrl.startsWith("https://antigravity.google.com")) {
                            Toast.makeText(
                                this@MainActivity,
                                "本地通道离线，已自动无缝切回云端会话",
                                Toast.LENGTH_SHORT
                            ).show()
                            view?.loadUrl(cloudFallback)
                            return
                        }
                    }
                    val code = error?.errorCode ?: 0
                    if (code == ERROR_HOST_LOOKUP || code == ERROR_CONNECT || code == ERROR_TIMEOUT) {
                        Toast.makeText(
                            this@MainActivity,
                            "目标不可达，三指轻点可一键扫描本地电脑或切换云端",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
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
        }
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
                "再按一次返回桌面（三指轻点或长按返回呼出菜单）",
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
