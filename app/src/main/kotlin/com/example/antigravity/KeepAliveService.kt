package com.example.antigravity

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Persistent foreground service that elevates process adj priority (PERCEPTIBLE_APP_ADJ)
 * so Android lmkd / CachedAppOptimizer / OEM ROM cleaners do not freeze or kill the WebView
 * session in the background, while keeping Wi-Fi in low-latency mode to avoid PSP stalls.
 */
class KeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "antigravity_keepalive_channel"
        private const val NOTIFICATION_ID = 10042
        private const val HEARTBEAT_INTERVAL_MS = 25_000L

        const val ACTION_START = "com.example.antigravity.action.START_KEEPALIVE"
        const val ACTION_STOP = "com.example.antigravity.action.STOP_KEEPALIVE"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var heartbeatListener: (() -> Unit)? = null

        internal fun executeOnExecutorSafely(executor: ExecutorService, task: () -> Unit): Boolean {
            if (executor.isShutdown || executor.isTerminated) return false
            return try {
                executor.execute(task)
                true
            } catch (_: RejectedExecutionException) {
                false
            } catch (_: Exception) {
                false
            }
        }

        internal fun setRunningForTest(running: Boolean) {
            isRunning = running
        }

        fun start(context: Context) {
            try {
                val intent = Intent(context, KeepAliveService::class.java).apply {
                    action = ACTION_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Fallback if background start restriction triggers before foreground resume
            }
        }

        fun stop(context: Context) {
            try {
                val intent = Intent(context, KeepAliveService::class.java).apply {
                    action = ACTION_STOP
                }
                context.stopService(intent)
            } catch (_: Exception) {}
        }
    }

    @Volatile
    private var destroyed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var wifiLock: WifiManager.WifiLock? = null
    private var pulseWakeLock: PowerManager.WakeLock? = null

    private fun flushCookiesSafely() {
        if (destroyed) return
        executeOnExecutorSafely(ioExecutor) {
            try {
                CookieManager.getInstance().flush()
            } catch (_: Exception) {}
        }
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!isRunning || destroyed || ioExecutor.isShutdown) return
            acquireBriefWakePulse()
            heartbeatListener?.invoke()
            flushCookiesSafely()
            if (isRunning && !destroyed) {
                mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireLowLatencyWifiLock()
        preparePulseWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopKeepAlive()
            return START_NOT_STICKY
        }

        promoteToForeground()
        if (!isRunning) {
            isRunning = true
            mainHandler.removeCallbacks(heartbeatRunnable)
            mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
        }
        acquireLowLatencyWifiLock()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        flushCookiesSafely()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        mainHandler.removeCallbacks(heartbeatRunnable)
        releaseLocks()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopKeepAlive() {
        isRunning = false
        mainHandler.removeCallbacks(heartbeatRunnable)
        releaseLocks()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun promoteToForeground() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Antigravity 后台常驻保活",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持远程工作区长连接与内存常驻，防止切后台被系统回收刷新"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val resumeIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val contentPendingIntent = PendingIntent.getActivity(this, 0, resumeIntent, pendingFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Antigravity 远程工作区常驻中")
            .setContentText("连接保活与防刷新已开启 · 点击秒回会话")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)
            .build()
    }

    private fun acquireLowLatencyWifiLock() {
        try {
            if (wifiLock?.isHeld == true) return
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(lockMode, "Antigravity:LowLatencyWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun preparePulseWakeLock() {
        try {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            pulseWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Antigravity:HeartbeatPulse").apply {
                setReferenceCounted(false)
            }
        } catch (_: Exception) {}
    }

    private fun acquireBriefWakePulse() {
        try {
            pulseWakeLock?.acquire(2_500L)
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {}
        wifiLock = null

        try {
            if (pulseWakeLock?.isHeld == true) {
                pulseWakeLock?.release()
            }
        } catch (_: Exception) {}
        pulseWakeLock = null
    }
}
