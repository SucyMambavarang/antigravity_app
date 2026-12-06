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
        private const val KEY_SESSION_URL = "session_target_url"
        private const val KEY_LAST_ACTIVE_URL = "session_last_active_url"
        private const val KEY_KEEPALIVE_ENABLED = "keepalive_forever_enabled"
        private const val KEY_FAST_IMAGE_UPLOAD = "fast_image_upload_enabled"
        private const val KEY_BATTERY_PROMPT_SHOWN = "battery_whitelist_prompted"

        private const val DEFAULT_TEMPLATE_URL = "https://antigravity.google.com"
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
                loadInitialTargetUrl()
            }
        } else {
            loadInitialTargetUrl()
        }
    }

    private fun loadInitialTargetUrl() {
        val savedUrl = getSavedSessionUrl()
        if (!savedUrl.isNullOrBlank()) {
            webView.loadUrl(savedUrl)
        } else {
            dismissSplashOverlay(immediate = true)
            showSessionConfigDialog(isFirstLaunch = true)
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

            // Prevent Android from waiving & killing the sandboxed Chromium renderer in background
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

    /**
     * Lightweight HTTP/2 & TLS tunnel keep-alive ping (<200B) that prevents mobile carrier NATs
     * and Clash/sing-box/v2ray TUN sockets from turning into half-open zombie TCP connections.
     */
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
                val probeUrl = URL(parsed.protocol, parsed.host, if (parsed.port != -1) parsed.port else parsed.defaultPort, "/favicon.ico")
                val t0 = SystemClock.elapsedRealtime()
                conn = (probeUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 4500
                    readTimeout = 4500
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("User-Agent", CHROME_UA)
                }
                conn.responseCode
                SystemClock.elapsedRealtime() - t0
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
            setPadding(dp(22), dp(22), dp(22), dp(20))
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
            text = "Antigravity 控制面板"
            textSize = 19f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        card.addView(titleView)

        val latencyStatusView = TextView(context).apply {
            text = "📡 正在检测链路延迟..."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(6), 0, dp(12))
        }
        card.addView(latencyStatusView)

        val probeBase = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
        probeTargetLatencyMs(probeBase) { rtt ->
            if (!dialog.isShowing) return@probeTargetLatencyMs
            if (rtt != null) {
                val qualityColor = when {
                    rtt < 250L -> "#4ADE80"
                    rtt < 650L -> "#FACC15"
                    else -> "#F87171"
                }
                latencyStatusView.setTextColor(Color.parseColor(qualityColor))
                latencyStatusView.text = "📡 当前远端握手延迟: ${rtt} ms · 三指轻点或长按返回随时呼出"
            } else {
                latencyStatusView.setTextColor(Color.parseColor("#F87171"))
                latencyStatusView.text = "⚠️ 远端链路不可达（请检查代理/网络节点后点击下方重连）"
            }
        }

        val inputEdit = EditText(context).apply {
            hint = "https://antigravity.google.com/..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 14f
            maxLines = 3
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
            }

            val existing = getSavedSessionUrl() ?: DEFAULT_TEMPLATE_URL
            setText(existing)
            setSelection(existing.length)
        }
        card.addView(inputEdit)

        val templateBtn = TextView(context).apply {
            text = "使用默认地址: antigravity.google.com"
            textSize = 12f
            setTextColor(Color.parseColor("#60A5FA"))
            setPadding(0, dp(8), 0, dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                inputEdit.setText(DEFAULT_TEMPLATE_URL)
                inputEdit.setSelection(DEFAULT_TEMPLATE_URL.length)
            }
        }
        card.addView(templateBtn)

        val optionsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
        }

        fun createToggleItem(
            labelProvider: () -> String,
            activeProvider: () -> Boolean,
            onToggle: () -> Unit
        ): TextView {
            return TextView(context).apply {
                textSize = 13f
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(8)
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
            text = "🚀 刷新底层连接池并无损重连 (切换代理节点后推荐)"
            textSize = 13f
            setTextColor(Color.parseColor("#FDE047"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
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
                val target = webView.url?.takeIf { it.startsWith("http") }
                    ?: getLastActiveUrl()
                    ?: getSavedSessionUrl()
                    ?: DEFAULT_TEMPLATE_URL
                webView.reload()
                if (webView.url.isNullOrBlank()) {
                    webView.loadUrl(target)
                }
                applyImmersiveFullScreen()
            }
        }
        optionsBox.addView(reconnectBtn)

        val switchAccountBtn = TextView(context).apply {
            text = "🔄 切换谷歌账号 (Switch Google Account)"
            textSize = 13f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 8 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#0284C7"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                val chooserUrl = "https://accounts.google.com/AccountChooser?continue=https://antigravity.google.com/"
                saveSessionUrl(DEFAULT_TEMPLATE_URL)
                webView.loadUrl(chooserUrl)
                applyImmersiveFullScreen()
            }
        }
        optionsBox.addView(switchAccountBtn)

        val clearSessionBtn = TextView(context).apply {
            text = "🧹 清除登录凭证并重新登录 (Clear Session & Re-login)"
            textSize = 12f
            setTextColor(Color.parseColor("#F87171"))
            setPadding(dp(4), dp(10), 0, dp(2))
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
            text = "加载地址"
            setTextColor(Color.WHITE)
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = 8 * density
            }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                var url = inputEdit.text.toString().trim()
                if (url.isEmpty()) {
                    url = DEFAULT_TEMPLATE_URL
                } else if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    url = "https://$url"
                }

                saveSessionUrl(url)
                saveLastActiveUrl(url)
                webView.loadUrl(url)
                dialog.dismiss()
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
                (displayMetrics.widthPixels * 0.92).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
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

                // Idempotent style + preconnect warm-up (zero invasive auto-clicking)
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

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // Properly replace the dead WebView instance instead of calling loadUrl on a dead renderer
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
                    val code = error?.errorCode ?: 0
                    if (code == ERROR_HOST_LOOKUP || code == ERROR_CONNECT || code == ERROR_TIMEOUT) {
                        Toast.makeText(
                            this@MainActivity,
                            "网络波动，恢复网络后将自动重连（三指轻点可手动切换地址）",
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

        // 1. Exit HTML5 / Custom Fullscreen View if active
        if (customFullscreenView != null) {
            webView.webChromeClient?.onHideCustomView()
            return
        }

        if (!::webView.isInitialized) {
            handleRootDoubleBackExit()
            return
        }

        // 2. Ask SPA DOM whether a modal/dialog/menu/fullscreen overlay can be dismissed in-place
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
                    // Overlay dismissed inside SPA; stay in current workspace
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

    /**
     * Navigates back through WebView history while skipping stale intermediate Google OAuth
     * sign-in pages once the user is already inside the authenticated Antigravity workspace.
     */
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
                val steps = idx - curIdx // negative offset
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
            // Move task to background (never finish()), preserving WebView DOM & live connections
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
