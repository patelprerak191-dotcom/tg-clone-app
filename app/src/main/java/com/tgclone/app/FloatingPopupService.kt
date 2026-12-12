package com.tgclone.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.math.abs

class FloatingPopupService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var rootContainer: FrameLayout
    private lateinit var bubbleView: TextView
    private lateinit var panelCard: LinearLayout

    private val executor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private var isExpanded = false
    private var currentPopupTab = 0

    private lateinit var tabWebBtn: Button
    private lateinit var tabTgBtn: Button
    private lateinit var tabStatBtn: Button
    private lateinit var pageWeb: LinearLayout
    private lateinit var pageTg: LinearLayout
    private lateinit var pageStat: LinearLayout

    private lateinit var webUrlInput: EditText
    private lateinit var detectedBadge: TextView
    private lateinit var customNameInput: EditText
    private lateinit var courseWebView: WebView

    private lateinit var tgChannelInput: EditText
    private lateinit var tgVideosContainer: LinearLayout

    private lateinit var popupStatusText: TextView
    private lateinit var popupProgressBar: ProgressBar
    private lateinit var popupProgressLabel: TextView

    private var capturedUrl = ""
    private var capturedHeadersJson = ""
    private var capturedSourceType = "external"

    companion object {
        private const val CHANNEL_ID = "tgclone_floating_popup"
        private const val NOTIF_ID = 2002
        const val PREFS_NAME = "tgclone_popup_prefs"
        const val KEY_SHARED_TEXT = "pending_shared_text"
    }

    private val statusPoll = object : Runnable {
        override fun run() {
            if (isExpanded) {
                refreshPopupStatus()
            }
            uiHandler.postDelayed(this, 2000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundSafe()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createOverlayViews()
        uiHandler.post(statusPoll)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val shared = intent?.getStringExtra("shared_url")
            ?: getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SHARED_TEXT, null)

        if (!shared.isNullOrBlank()) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().remove(KEY_SHARED_TEXT).apply()
            val extracted = extractFirstUrl(shared) ?: shared.trim()
            uiHandler.post {
                expandPanel()
                applyIncomingLink(extracted)
            }
        }
        return START_STICKY
    }

    private fun startForegroundSafe() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Floating Video Catcher Popup",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(ch)
            }
            val openApp = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(this, 201, openApp, piFlags)
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notif = builder
                .setContentTitle("🪟 Floating Video Catcher Active")
                .setContentText("Tap bubble over any app to catch & stream videos")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setContentIntent(pi)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun boxBg(colorHex: String, strokeHex: String = "#334155", radiusDp: Int = 14): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun makeSmallBtn(label: String, bgHex: String, weight: Float = 1f, marginRightDp: Int = 0, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = boxBg(bgHex, bgHex, 10)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                setMargins(0, dp(4), dp(marginRightDp), dp(4))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeInput(hintText: String): EditText {
        return EditText(this).apply {
            hint = hintText
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 12f
            setSingleLine(true)
            background = boxBg("#0B1220", "#334155", 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(6)) }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "SetJavaScriptEnabled")
    private fun createOverlayViews() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(140)
        }

        rootContainer = FrameLayout(this)

        bubbleView = TextView(this).apply {
            text = "⚡"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#2563EB"))
                setStroke(dp(2), Color.parseColor("#38BDF8"))
            }
            layoutParams = FrameLayout.LayoutParams(dp(54), dp(54))
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = layoutParams.x
                    initY = layoutParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    layoutParams.x = initX + dx
                    layoutParams.y = initY + dy
                    try {
                        windowManager.updateViewLayout(rootContainer, layoutParams)
                    } catch (_: Throwable) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expandPanel()
                    }
                    true
                }
                else -> false
            }
        }

        panelCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxBg("#0F172A", "#38BDF8", 16)
            setPadding(dp(12), dp(10), dp(12), dp(12))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(335), WindowManager.LayoutParams.WRAP_CONTENT)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val dragTitle = TextView(this).apply {
            text = "🪟 Universal Video Catcher"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        dragTitle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = layoutParams.x
                    initY = layoutParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    layoutParams.x = initX + (event.rawX - touchX).toInt()
                    layoutParams.y = initY + (event.rawY - touchY).toInt()
                    try {
                        windowManager.updateViewLayout(rootContainer, layoutParams)
                    } catch (_: Throwable) {
                    }
                    true
                }
                else -> false
            }
        }

        val minBtn = Button(this).apply {
            text = "—"
            setTextColor(Color.WHITE)
            textSize = 12f
            background = boxBg("#334155", "#475569", 8)
            setPadding(dp(10), dp(2), dp(10), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(30)).apply { setMargins(0, 0, dp(6), 0) }
            setOnClickListener { collapsePanel() }
        }
        val closeBtn = Button(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 12f
            background = boxBg("#DC2626", "#DC2626", 8)
            setPadding(dp(10), dp(2), dp(10), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(30))
            setOnClickListener { stopSelf() }
        }
        topBar.addView(dragTitle)
        topBar.addView(minBtn)
        topBar.addView(closeBtn)
        panelCard.addView(topBar)

        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        tabWebBtn = makeSmallBtn("🌐 Course / Web", "#2563EB", 1f, 4) { switchPopupTab(0) }
        tabTgBtn = makeSmallBtn("📱 TG Videos", "#1E293B", 1f, 4) { switchPopupTab(1) }
        tabStatBtn = makeSmallBtn("📊 Status", "#1E293B", 0.85f, 0) { switchPopupTab(2) }
        tabRow.addView(tabWebBtn)
        tabRow.addView(tabTgBtn)
        tabRow.addView(tabStatBtn)
        panelCard.addView(tabRow)

        pageWeb = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val urlBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        webUrlInput = EditText(this).apply {
            hint = "Paste course URL or video link..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 11f
            setSingleLine(true)
            background = boxBg("#0B1220", "#334155", 8)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(4), 0)
            }
        }
        val goBtn = Button(this).apply {
            text = "Go"
            setTextColor(Color.WHITE)
            textSize = 11f
            isAllCaps = false
            background = boxBg("#0284C7", "#0284C7", 8)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(34)).apply { setMargins(0, 0, dp(4), 0) }
            setOnClickListener {
                val u = webUrlInput.text.toString().trim()
                if (u.isNotBlank()) {
                    applyIncomingLink(u)
                }
            }
        }
        val pasteBtn = Button(this).apply {
            text = "📋"
            setTextColor(Color.WHITE)
            textSize = 11f
            background = boxBg("#334155", "#475569", 8)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(34))
            setOnClickListener { grabFromClipboard() }
        }
        urlBarRow.addView(webUrlInput)
        urlBarRow.addView(goBtn)
        urlBarRow.addView(pasteBtn)
        pageWeb.addView(urlBarRow)

        courseWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(165)
            ).apply { setMargins(0, dp(6), 0, dp(6)) }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.userAgentString = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val reqUrl = request?.url?.toString() ?: return null
                    val lower = reqUrl.lowercase()
                    if (isDrmStreamUrl(lower)) {
                        uiHandler.post {
                            onDrmStreamDetected(reqUrl)
                        }
                    } else if (isVideoStreamUrl(lower)) {
                        val hdrs = JSONObject()
                        try {
                            request.requestHeaders?.forEach { (k, v) -> hdrs.put(k, v) }
                            val cookie = CookieManager.getInstance().getCookie(reqUrl)
                            if (!cookie.isNullOrBlank()) hdrs.put("Cookie", cookie)
                        } catch (_: Throwable) {
                        }
                        uiHandler.post {
                            onStreamDetected(reqUrl, hdrs.toString(), view?.title ?: "")
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
        }
        pageWeb.addView(courseWebView)
        panelCard.addView(pageWeb)

        pageTg = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val tgRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tgChannelInput = EditText(this).apply {
            hint = "Channel link/@user (Blank = Recent)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 11f
            setSingleLine(true)
            background = boxBg("#0B1220", "#334155", 8)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(4), 0)
            }
        }
        val fetchTgBtn = Button(this).apply {
            text = "🔄 Scan"
            setTextColor(Color.WHITE)
            textSize = 11f
            isAllCaps = false
            background = boxBg("#7C3AED", "#7C3AED", 8)
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(34))
            setOnClickListener { loadRecentTgVideos() }
        }
        tgRow.addView(tgChannelInput)
        tgRow.addView(fetchTgBtn)
        pageTg.addView(tgRow)

        val tgScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(155)
            ).apply { setMargins(0, dp(6), 0, dp(6)) }
        }
        tgVideosContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tgVideosContainer.addView(TextView(this).apply {
            text = "Tap '🔄 Scan' to list recent restricted Telegram videos (no link copy needed)."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(dp(4), dp(8), dp(4), dp(8))
        })
        tgScroll.addView(tgVideosContainer)
        pageTg.addView(tgScroll)
        panelCard.addView(pageTg)

        pageStat = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        popupStatusText = TextView(this).apply {
            text = "Ready"
            setTextColor(Color.parseColor("#E0F2FE"))
            textSize = 11f
            setPadding(0, dp(4), 0, dp(6))
        }
        popupProgressLabel = TextView(this).apply {
            text = "0% • RAM Streaming Ready"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 11f
            setPadding(0, 0, 0, dp(4))
        }
        popupProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8))
        }
        pageStat.addView(popupStatusText)
        pageStat.addView(popupProgressLabel)
        pageStat.addView(popupProgressBar)
        pageStat.addView(makeSmallBtn("↗️ Open Main App", "#334155", 1f, 0) {
            val open = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(open)
            collapsePanel()
        })
        panelCard.addView(pageStat)

        detectedBadge = TextView(this).apply {
            text = "⚪ Play a course video above or paste/select a video"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            background = boxBg("#0B1220", "#1E3A5F", 8)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }
        }
        panelCard.addView(detectedBadge)

        customNameInput = makeInput("✏️ Custom Video Name (e.g. Lecture_01_Physics)")
        panelCard.addView(customNameInput)

        val actionBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actionBtns.addView(makeSmallBtn("⚡ Send to TG (RAM)", "#10B981", 1.25f, 6) {
            triggerPopupTransfer("telegram")
        })
        actionBtns.addView(makeSmallBtn("⬇️ Save Phone", "#0284C7", 1f, 0) {
            triggerPopupTransfer("phone")
        })
        panelCard.addView(actionBtns)

        rootContainer.addView(bubbleView)
        rootContainer.addView(panelCard)
        windowManager.addView(rootContainer, layoutParams)
    }

    private fun switchPopupTab(idx: Int) {
        currentPopupTab = idx
        val btns = listOf(tabWebBtn, tabTgBtn, tabStatBtn)
        val pages = listOf(pageWeb, pageTg, pageStat)
        for (i in btns.indices) {
            val sel = (i == idx)
            btns[i].background = boxBg(if (sel) "#2563EB" else "#1E293B", if (sel) "#38BDF8" else "#334155", 10)
            pages[i].visibility = if (sel) View.VISIBLE else View.GONE
        }
        if (idx == 1) {
            loadRecentTgVideos()
        } else if (idx == 2) {
            refreshPopupStatus()
        }
    }

    private fun expandPanel() {
        isExpanded = true
        bubbleView.visibility = View.GONE
        panelCard.visibility = View.VISIBLE
        layoutParams.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        try {
            windowManager.updateViewLayout(rootContainer, layoutParams)
        } catch (_: Throwable) {
        }
        grabFromClipboard(silent = true)
    }

    private fun collapsePanel() {
        isExpanded = false
        panelCard.visibility = View.GONE
        bubbleView.visibility = View.VISIBLE
        layoutParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        try {
            windowManager.updateViewLayout(rootContainer, layoutParams)
        } catch (_: Throwable) {
        }
    }

    private fun extractFirstUrl(text: String): String? {
        val m = Regex("""https?://\S+""").find(text)
        return m?.value?.trimEnd(')', ']', '>', '"', '\'')
    }

    private fun isDrmStreamUrl(lowerUrl: String): Boolean {
        val clean = lowerUrl.substringBefore("?")
        return clean.endsWith(".tsc") ||
               clean.endsWith(".mpd") ||
               lowerUrl.contains(".tsc?") ||
               lowerUrl.contains("hls-drm") ||
               lowerUrl.contains("widevine") ||
               lowerUrl.contains("fairplay") ||
               lowerUrl.contains("skd://")
    }

    private fun onDrmStreamDetected(streamUrl: String) {
        capturedUrl = ""
        capturedHeadersJson = ""
        capturedSourceType = "drm"
        detectedBadge.text = "🔒 DRM Protected Stream (Not Supported): ${streamUrl.take(65)}"
        detectedBadge.setTextColor(Color.parseColor("#FCA5A5"))
    }

    private fun isVideoStreamUrl(lowerUrl: String): Boolean {
        if (isDrmStreamUrl(lowerUrl)) return false
        val clean = lowerUrl.substringBefore("?")
        return clean.endsWith(".mp4") ||
               clean.endsWith(".m3u8") ||
               clean.endsWith(".mkv") ||
               clean.endsWith(".webm") ||
               clean.endsWith(".mov") ||
               lowerUrl.contains(".m3u8?") ||
               lowerUrl.contains(".mp4?")
    }

    private fun grabFromClipboard(silent: Boolean = false) {
        try {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cb.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim() ?: ""
            val url = extractFirstUrl(clipText)
            if (!url.isNullOrBlank() && url != capturedUrl) {
                webUrlInput.setText(url)
                applyIncomingLink(url)
                if (!silent) toast("📋 Link detected from clipboard!")
            } else if (!silent) {
                toast("Clipboard me koi naya link nahi mila")
            }
        } catch (_: Throwable) {
        }
    }

    private fun applyIncomingLink(rawInput: String) {
        var u = rawInput.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = "https://$u"
        }
        webUrlInput.setText(u)
        val lower = u.lowercase()
        if (isDrmStreamUrl(lower)) {
            onDrmStreamDetected(u)
            toast("🔒 DRM Encrypted Stream (.tsc/DRM) download nahi ho sakta.")
        } else if (lower.contains("t.me/")) {
            capturedUrl = u
            capturedSourceType = "telegram"
            detectedBadge.text = "📱 Telegram Video Link Ready: $u"
            detectedBadge.setTextColor(Color.parseColor("#34D399"))
        } else if (isVideoStreamUrl(lower)) {
            onStreamDetected(u, "", "")
        } else {
            courseWebView.loadUrl(u)
            detectedBadge.text = "🌐 Loading page... Play video to auto-detect stream"
            detectedBadge.setTextColor(Color.parseColor("#38BDF8"))
        }
    }

    private fun onStreamDetected(streamUrl: String, headersJson: String, pageTitle: String) {
        capturedUrl = streamUrl
        capturedHeadersJson = headersJson
        capturedSourceType = "external"

        val kind = if (streamUrl.lowercase().contains(".m3u8")) "HLS Course Stream (.m3u8)" else "Direct Video (.mp4)"
        detectedBadge.text = "🎬 Detected ($kind): $streamUrl"
        detectedBadge.setTextColor(Color.parseColor("#34D399"))

        if (customNameInput.text.toString().isBlank()) {
            val cleanTitle = pageTitle.replace(Regex("""[\\/:*?"<>|]+"""), "_").trim()
            if (cleanTitle.isNotBlank() && cleanTitle.length <= 60) {
                customNameInput.setText(cleanTitle)
            } else {
                try {
                    val pathName = URLDecoder.decode(streamUrl.substringBefore("?").substringAfterLast("/"), "UTF-8")
                    if (pathName.isNotBlank()) customNameInput.setText(pathName.substringBeforeLast("."))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun loadRecentTgVideos() {
        val ch = tgChannelInput.text.toString().trim()
        tgVideosContainer.removeAllViews()
        tgVideosContainer.addView(TextView(this).apply {
            text = "⏳ Scanning Telegram videos..."
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
        })

        executor.execute {
            val res = safeJson(pyCall("ui_get_recent_tg_videos", ch, 12))
            uiHandler.post {
                tgVideosContainer.removeAllViews()
                if (!res.optBoolean("ok")) {
                    tgVideosContainer.addView(TextView(this).apply {
                        text = res.optString("msg", "Could not load videos")
                        setTextColor(Color.parseColor("#FCA5A5"))
                        textSize = 11f
                    })
                    return@post
                }
                val vids = res.optJSONArray("videos") ?: JSONArray()
                if (vids.length() == 0) {
                    tgVideosContainer.addView(TextView(this).apply {
                        text = "No recent videos found. Paste channel link above & tap Scan."
                        setTextColor(Color.parseColor("#94A3B8"))
                        textSize = 11f
                    })
                    return@post
                }
                for (i in 0 until vids.length()) {
                    val v = vids.getJSONObject(i)
                    val vName = v.optString("name", "Video")
                    val vSize = v.optDouble("size_mb", 0.0)
                    val vChat = v.optString("chat_title", "")
                    val vLink = v.optString("link", "")

                    val itemBtn = Button(this).apply {
                        text = "🎬 $vName (${vSize} MB)\n📂 $vChat"
                        setTextColor(Color.WHITE)
                        textSize = 11f
                        isAllCaps = false
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        background = boxBg("#1E293B", "#334155", 8)
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(3), 0, dp(3)) }
                        setOnClickListener {
                            capturedUrl = vLink
                            capturedSourceType = "telegram"
                            detectedBadge.text = "✅ Selected TG Video: $vName ($vSize MB)"
                            detectedBadge.setTextColor(Color.parseColor("#34D399"))
                            customNameInput.setText(vName.substringBeforeLast("."))
                            toast("Selected! Edit name if needed & tap Send.")
                        }
                    }
                    tgVideosContainer.addView(itemBtn)
                }
            }
        }
    }

    private fun triggerPopupTransfer(mode: String) {
        val typedUrl = webUrlInput.text.toString().trim()
        val finalUrl = if (capturedUrl.isNotBlank()) capturedUrl else typedUrl
        if (finalUrl.isBlank()) {
            if (capturedSourceType == "drm") {
                toast("🔒 Ye video DRM-encrypted (.tsc) hai, isliye transfer nahi hoga.")
            } else {
                toast("⚠️ Pehle koi video play karein, link paste karein, ya TG video select karein!")
            }
            return
        }
        if (isDrmStreamUrl(finalUrl.lowercase())) {
            onDrmStreamDetected(finalUrl)
            toast("🔒 DRM Protected Stream (.tsc/DRM) download nahi ho sakta.")
            return
        }

        val customName = customNameInput.text.toString().trim()
        val isTg = capturedSourceType == "telegram" || finalUrl.lowercase().contains("t.me/")

        toast("🚀 Starting transfer...")
        executor.execute {
            val rawRes = if (isTg) {
                if (mode == "telegram") {
                    pyCall("ui_single_to_group_named", finalUrl, customName)
                } else {
                    pyCall("ui_single_download_named", finalUrl, customName)
                }
            } else {
                pyCall("ui_transfer_external_url", finalUrl, customName, mode, capturedHeadersJson)
            }
            val obj = safeJson(rawRes)
            uiHandler.post {
                toast(obj.optString("msg", "Started"))
                if (obj.optBoolean("ok")) {
                    collapsePanel()
                }
            }
        }
    }

    private fun refreshPopupStatus() {
        executor.execute {
            val obj = safeJson(pyCall("ui_get_state"))
            if (!obj.has("status")) return@execute
            uiHandler.post {
                popupStatusText.text = obj.optString("status", "Running...")
                popupProgressBar.progress = obj.optInt("progress_pct", 0)
                val det = obj.optString("progress_detail", "")
                if (det.isNotBlank()) popupProgressLabel.text = det
            }
        }
    }

    private fun pyCall(func: String, vararg args: Any): String {
        return try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(applicationContext))
            }
            val mod = Python.getInstance().getModule("engine")
            val res = mod.callAttr(func, *args)
            res?.toString() ?: """{"ok":true,"msg":"Done"}"""
        } catch (t: Throwable) {
            val clean = (t.message ?: "Error").replace("\"", "'").replace("\n", " ")
            """{"ok":false,"msg":"$clean"}"""
        }
    }

    private fun safeJson(raw: String): JSONObject {
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject("""{"ok":false,"msg":"Invalid response"}""")
        }
    }

    private fun toast(msg: String) {
        if (msg.isNotBlank()) {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(statusPoll)
        try {
            courseWebView.destroy()
        } catch (_: Throwable) {
        }
        try {
            windowManager.removeView(rootContainer)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
