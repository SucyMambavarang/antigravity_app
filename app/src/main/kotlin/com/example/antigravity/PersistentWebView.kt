package com.example.antigravity

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebView

/**
 * Custom WebView that prevents Chromium AwContents from entering hidden-tab throttling,
 * dropping active SSE/WebSocket/HTTP2 streams, or marking the sandboxed renderer as expendable
 * when the user switches to another app or locks the screen.
 */
class PersistentWebView(context: Context) : WebView(context) {

    var keepSessionAliveInBackground: Boolean = true

    @Volatile
    var isDestroyedFlag: Boolean = false
        private set

    private val mainLooperHandler = Handler(Looper.getMainLooper())

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepSessionAliveInBackground && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }

    fun evaluateJavascriptSafely(script: String, resultCallback: ValueCallback<String>? = null) {
        if (isDestroyedFlag) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!isDestroyedFlag) {
                try {
                    evaluateJavascript(script, resultCallback)
                } catch (_: Throwable) {}
            }
        } else {
            mainLooperHandler.post {
                if (!isDestroyedFlag) {
                    try {
                        evaluateJavascript(script, resultCallback)
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    override fun destroy() {
        keepSessionAliveInBackground = false
        isDestroyedFlag = true
        super.destroy()
    }
}
