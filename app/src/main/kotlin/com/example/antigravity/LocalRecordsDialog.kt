package com.example.antigravity

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Executors

/**
 * Native 15ms Local Records Viewer overlay:
 * Directly pulls PC local transcripts (`~/.gemini/antigravity/brain`) over physical Wi-Fi / USB
 * (`Proxy.NO_PROXY`, zero overseas roundtrip) while keeping the main screen 100% original web UI.
 */
object LocalRecordsDialog {

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun show(context: Context) {
        val snap = LocalChannelMultiplexer.currentSnapshot
        val host = when (snap.kind) {
            LinkKind.WIRED -> "127.0.0.1"
            LinkKind.WIRELESS, LinkKind.REMOTE_LAN -> snap.endpointHost
            else -> null
        }

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 16 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
            }
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }

        val backBtn = TextView(context).apply {
            text = "← 列表"
            textSize = 12.5f
            setTextColor(Color.parseColor("#60A5FA"))
            setPadding(dp(8), dp(5), dp(10), dp(5))
            visibility = View.GONE
        }

        val titleView = TextView(context).apply {
            text = "⚡ 本机极速记录 (直拉电脑硬盘)"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeBtn = TextView(context).apply {
            text = "✕ 关闭"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(10), dp(5), dp(4), dp(5))
            setOnClickListener { dialog.dismiss() }
        }

        headerRow.addView(backBtn)
        headerRow.addView(titleView)
        headerRow.addView(closeBtn)
        root.addView(headerRow)

        val statusBar = TextView(context).apply {
            text = if (host != null) "正在直连 $host:8765 拉取本机记录..." else "⚠️ 当前未连上电脑本地通道"
            textSize = 11.5f
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(statusBar)

        val scrollView = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.68).toInt()
            )
        }

        val contentList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(contentList)
        root.addView(scrollView)

        dialog.setContentView(root)
        dialog.show()
        dialog.window?.setLayout(
            (context.resources.displayMetrics.widthPixels * 0.94).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        if (host.isNullOrBlank()) return

        val wifiNet = if (snap.kind == LinkKind.WIRELESS) {
            LocalChannelMultiplexer.findPhysicalWifiNetwork(context)
        } else {
            null
        }

        fun loadConversationDetail(convId: String, convTitle: String) {
            backBtn.visibility = View.VISIBLE
            titleView.text = convTitle.take(20)
            statusBar.text = "正在直拉尾部记录..."
            contentList.removeAllViews()

            ioExecutor.execute {
                val t0 = SystemClock.elapsedRealtime()
                val json = fetchJson(wifiNet, "http://$host:8765/api/conversation/$convId")
                val costMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)

                mainHandler.post {
                    if (!dialog.isShowing) return@post
                    if (json == null) {
                        statusBar.text = "❌ 拉取失败"
                        return@post
                    }
                    val sizeKb = json.optInt("fileSizeKB", 0)
                    val steps = json.optJSONArray("steps")
                    statusBar.text = "⚡ 本机直拉成功 · 耗时 ${costMs}ms (原日志 ${sizeKb}KB · 显示最近 ${steps?.length() ?: 0} 条)"

                    if (steps != null) {
                        for (i in 0 until steps.length()) {
                            val st = steps.optJSONObject(i) ?: continue
                            val isUser = st.optString("type") == "USER_INPUT"
                            val body = st.optString("content", "").trim()
                            val toolsArr = st.optJSONArray("tools")
                            val toolsText = if (toolsArr != null && toolsArr.length() > 0) {
                                (0 until toolsArr.length()).joinToString(", ") { toolsArr.optString(it) }
                            } else ""

                            val bubble = LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(11), dp(9), dp(11), dp(9))
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { bottomMargin = dp(8) }
                                background = GradientDrawable().apply {
                                    setColor(Color.parseColor(if (isUser) "#1D4ED8" else "#1E293B"))
                                    cornerRadius = 10 * density
                                    setStroke(
                                        (1 * density).toInt().coerceAtLeast(1),
                                        Color.parseColor(if (isUser) "#3B82F6" else "#334155")
                                    )
                                }
                            }

                            if (toolsText.isNotEmpty()) {
                                bubble.addView(TextView(context).apply {
                                    text = "🔧 $toolsText"
                                    textSize = 10.5f
                                    setTextColor(Color.parseColor("#93C5FD"))
                                    setPadding(0, 0, 0, dp(4))
                                })
                            }
                            if (body.isNotEmpty()) {
                                bubble.addView(TextView(context).apply {
                                    text = if (body.length > 2200) body.take(2200) + "\n...(已截断)" else body
                                    textSize = 12.5f
                                    setTextColor(Color.parseColor("#F8FAFC"))
                                    setLineSpacing(0f, 1.25f)
                                    setTextIsSelectable(true)
                                })
                            }
                            contentList.addView(bubble)
                        }
                    }
                    scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }

        fun loadList() {
            backBtn.visibility = View.GONE
            titleView.text = "⚡ 本机极速记录 (直拉电脑硬盘)"
            statusBar.text = "正在扫描本机会话目录..."
            contentList.removeAllViews()

            ioExecutor.execute {
                val t0 = SystemClock.elapsedRealtime()
                val json = fetchJson(wifiNet, "http://$host:8765/api/conversations")
                val costMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)

                mainHandler.post {
                    if (!dialog.isShowing) return@post
                    if (json == null) {
                        statusBar.text = "❌ 无法连接电脑 $host:8765"
                        return@post
                    }
                    val total = json.optInt("totalConversations", 0)
                    val items = json.optJSONArray("items")
                    statusBar.text = "⚡ 本机共 $total 个会话 · 列表直拉耗时 ${costMs}ms（零外网中转）"

                    if (items != null) {
                        for (i in 0 until items.length()) {
                            val item = items.optJSONObject(i) ?: continue
                            val cid = item.optString("id")
                            val ctitle = item.optString("title", cid)
                            val csnip = item.optString("snippet", "")
                            val sizeKb = item.optInt("sizeKB", 1)
                            val sizeLabel = if (sizeKb >= 1024) String.format("%.1fMB", sizeKb / 1024.0) else "${sizeKb}KB"

                            val row = LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(12), dp(10), dp(12), dp(10))
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { bottomMargin = dp(7) }
                                background = GradientDrawable().apply {
                                    setColor(Color.parseColor("#1E293B"))
                                    cornerRadius = 10 * density
                                    setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#334155"))
                                }
                                setOnClickListener {
                                    loadConversationDetail(cid, ctitle)
                                }
                            }
                            row.addView(TextView(context).apply {
                                text = "$ctitle  [$sizeLabel]"
                                textSize = 13f
                                setTypeface(typeface, Typeface.BOLD)
                                setTextColor(Color.parseColor("#F8FAFC"))
                                maxLines = 1
                            })
                            if (csnip.isNotEmpty()) {
                                row.addView(TextView(context).apply {
                                    text = csnip
                                    textSize = 11.5f
                                    setTextColor(Color.parseColor("#94A3B8"))
                                    maxLines = 1
                                    setPadding(0, dp(3), 0, 0)
                                })
                            }
                            contentList.addView(row)
                        }
                    }
                }
            }
        }

        backBtn.setOnClickListener { loadList() }
        loadList()
    }

    private fun fetchJson(network: Network?, urlString: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            conn = ((network?.openConnection(url, Proxy.NO_PROXY)
                ?: url.openConnection(Proxy.NO_PROXY)) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1500
                readTimeout = 3000
                useCaches = false
            }
            if (conn.responseCode == 200) {
                JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {}
        }
    }
}
