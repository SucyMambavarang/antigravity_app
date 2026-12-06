package com.example.antigravity

import android.content.Context
import android.view.View
import android.webkit.WebView

/**
 * Custom WebView that prevents Chromium AwContents from entering hidden-tab throttling,
 * dropping active SSE/WebSocket/HTTP2 streams, or marking the sandboxed renderer as expendable
 * when the user switches to another app or locks the screen.
 */
class PersistentWebView(context: Context) : WebView(context) {

    var keepSessionAliveInBackground: Boolean = true

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepSessionAliveInBackground && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }
}
