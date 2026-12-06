package com.example.antigravity

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

internal data class BadgeRenderState(
    val text: String,
    val strokeHex: String
)

/**
 * Compact, draggable top-right pill badge showing real-time link state
 * (Wired / Wireless / Remote LAN / Cloud / Offline), RTT, and compact throughput.
 */
@SuppressLint("ClickableViewAccessibility")
class LinkStatusBadgeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextView(context, attrs, defStyleAttr) {

    private var onBadgeClickListener: (() -> Unit)? = null
    private var currentStrokeHex: String = "#38BDF8"

    init {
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

        var downRawX = 0f
        var downRawY = 0f
        var startTransX = 0f
        var startTransY = 0f
        var dragging = false
        val touchSlop = dp(8)

        setOnTouchListener { v, event ->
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
                        val parentView = v.parent as? View
                        if (parentView != null && parentView.width > 0 && parentView.height > 0 && v.width > 0 && v.height > 0) {
                            val (clampedX, clampedY) = clampDragTranslation(
                                targetTransX = startTransX + dx,
                                targetTransY = startTransY + dy,
                                viewLeft = v.left,
                                viewTop = v.top,
                                viewWidth = v.width,
                                viewHeight = v.height,
                                parentWidth = parentView.width,
                                parentHeight = parentView.height
                            )
                            v.translationX = clampedX
                            v.translationY = clampedY
                        } else {
                            v.translationX = startTransX + dx
                            v.translationY = startTransY + dy
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        performClick()
                        onBadgeClickListener?.invoke()
                    }
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    fun setOnBadgeClickListener(listener: (() -> Unit)?) {
        onBadgeClickListener = listener
    }

    fun setBadgeVisible(visible: Boolean) {
        val targetVis = if (visible) View.VISIBLE else View.GONE
        if (Looper.myLooper() == Looper.getMainLooper()) {
            visibility = targetVis
        } else {
            post { visibility = targetVis }
        }
    }

    fun render(snapshot: LinkSnapshot) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyState(formatBadgeState(snapshot))
        } else {
            post { applyState(formatBadgeState(snapshot)) }
        }
    }

    fun bindTo(flow: StateFlow<LinkSnapshot>, scope: CoroutineScope): Job {
        return scope.launch(Dispatchers.Main.immediate) {
            flow.collect { snapshot ->
                applyState(formatBadgeState(snapshot))
            }
        }
    }

    private fun applyState(state: BadgeRenderState) {
        if (text.toString() != state.text) {
            text = state.text
        }
        if (currentStrokeHex != state.strokeHex) {
            currentStrokeHex = state.strokeHex
            background = buildBadgeBackground(state.strokeHex)
        }
    }

    private fun buildBadgeBackground(strokeHex: String): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(Color.parseColor("#CC0F172A"))
            cornerRadius = 999f * density
            setStroke((1.1f * density).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    companion object {
        internal fun clampDragTranslation(
            targetTransX: Float,
            targetTransY: Float,
            viewLeft: Int,
            viewTop: Int,
            viewWidth: Int,
            viewHeight: Int,
            parentWidth: Int,
            parentHeight: Int
        ): Pair<Float, Float> {
            if (parentWidth <= 0 || parentHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
                return targetTransX to targetTransY
            }
            val minTransX = -viewLeft.toFloat()
            val maxTransX = (parentWidth - viewWidth - viewLeft).toFloat()
            val minTransY = -viewTop.toFloat()
            val maxTransY = (parentHeight - viewHeight - viewTop).toFloat()
            val clampedX = if (minTransX <= maxTransX) targetTransX.coerceIn(minTransX, maxTransX) else minTransX
            val clampedY = if (minTransY <= maxTransY) targetTransY.coerceIn(minTransY, maxTransY) else minTransY
            return clampedX to clampedY
        }

        internal fun formatCompactTraffic(snapshot: LinkSnapshot): String {
            val bps = snapshot.speedBps
            return when {
                bps >= 1024L * 1024L -> String.format(Locale.US, " · %.1fMB/s", bps / 1048576.0)
                bps >= 2048L -> " · ${bps / 1024L}KB/s"
                snapshot.activeTunnels > 0 -> " · ${snapshot.activeTunnels}路"
                else -> ""
            }
        }

        internal fun formatBadgeState(snapshot: LinkSnapshot): BadgeRenderState {
            val rttPart = snapshot.rttMs?.let { " ${it}ms" } ?: ""
            val trafficPart = formatCompactTraffic(snapshot)
            return when (snapshot.kind) {
                LinkKind.WIRED -> BadgeRenderState(
                    text = "🟢 有线$rttPart$trafficPart",
                    strokeHex = "#22C55E"
                )
                LinkKind.WIRELESS -> BadgeRenderState(
                    text = "🟢 无线$rttPart$trafficPart",
                    strokeHex = "#22C55E"
                )
                LinkKind.REMOTE_LAN -> BadgeRenderState(
                    text = "🟢 组网$rttPart$trafficPart",
                    strokeHex = "#10B981"
                )
                LinkKind.CLOUD -> BadgeRenderState(
                    text = "🔵 云端直连$trafficPart",
                    strokeHex = "#38BDF8"
                )
                LinkKind.OFFLINE -> BadgeRenderState(
                    text = "🔴 网络断开",
                    strokeHex = "#EF4444"
                )
            }
        }
    }
}
