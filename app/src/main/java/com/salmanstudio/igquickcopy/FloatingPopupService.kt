package com.salmanstudio.igquickcopy

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

class FloatingPopupService : Service() {

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        private const val CHANNEL_ID = "ig_quick_copy_overlay"
        private const val NOTIF_ID = 2049
        const val ACTION_STOP = "com.salmanstudio.igquickcopy.STOP_POPUP"
    }

    private lateinit var windowManager: WindowManager
    private lateinit var themedContext: Context
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubbleView: View? = null
    private var autoPillView: TextView? = null
    private var autoStatusPill: TextView? = null
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private var bubbleAttached = false

    private var popupContainer: View? = null
    private var popupWebView: WebView? = null
    private lateinit var popupParams: WindowManager.LayoutParams
    private var popupAttached = false

    private val syncReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PrefsStore.ACTION_DATA_UPDATED -> {
                    popupWebView?.post {
                        popupWebView?.evaluateJavascript(
                            "window.refreshFromNative && window.refreshFromNative();",
                            null
                        )
                    }
                }
                PrefsStore.ACTION_AUTO_STATE -> {
                    mainHandler.post {
                        refreshBubbleAutoControls()
                        popupWebView?.evaluateJavascript(
                            "window.updateAutoStatus && window.updateAutoStatus();",
                            null
                        )
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        themedContext = ContextThemeWrapper(this, R.style.Theme_IGQuickCopy)

        startForegroundNotification()
        createBubbleView()
        createPopupView()
        showBubble()
        refreshBubbleAutoControls()

        val filter = IntentFilter().apply {
            addAction(PrefsStore.ACTION_DATA_UPDATED)
            addAction(PrefsStore.ACTION_AUTO_STATE)
        }
        ContextCompat.registerReceiver(this, syncReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        PrefsStore.notifyServiceState(this)

        checkLicenseOrStop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        AutoLoginAccessibilityService.stopAutoExternal(this, null)
        try { unregisterReceiver(syncReceiver) } catch (_: Exception) {}
        detachPopup()
        detachBubble()
        try {
            popupWebView?.stopLoading()
            popupWebView?.removeJavascriptInterface("AndroidBridge")
            popupWebView?.destroy()
        } catch (_: Exception) {}
        popupWebView = null
        PrefsStore.notifyServiceState(this)
        super.onDestroy()
    }

    private fun checkLicenseOrStop() {
        LicenseManager.verifyAsync(this) { result ->
            if (!result.allowed) {
                Toast.makeText(
                    applicationContext,
                    if (result.status == "EXPIRED") "Access expired" else "Access locked by Admin",
                    Toast.LENGTH_LONG
                ).show()
                stopSelf()
            }
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Floating IG Quick Copy",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the floating IG Quick Copy bubble active"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, FloatingPopupService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield_notif)
            .setContentTitle("IG Quick Copy Popup Active")
            .setContentText("Tap shield for list, or Play pill for Full/Semi Auto")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    // ---------------------------------------------------------
    // 1. Draggable Floating Shield Bubble + Quick Auto Play/Stop Pill
    // ---------------------------------------------------------
    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleView() {
        val bubbleSize = dp(54)
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val edgeMargin = dp(10)

        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - dp(66) - edgeMargin
            y = (screenH * 0.30f).toInt()
        }

        val wrapper = LinearLayout(themedContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }

        // Top Shield Bubble (tap -> open popup list, drag -> move)
        val shieldBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#FFFFFF"))
            setStroke(dp(2), Color.parseColor("#29A2E4"))
        }
        val shieldBtn = FrameLayout(themedContext).apply {
            background = shieldBg
            elevation = dp(7).toFloat()
            layoutParams = LinearLayout.LayoutParams(bubbleSize, bubbleSize)
            val icon = ImageView(themedContext).apply {
                setImageResource(R.drawable.ic_shield_bubble)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = dp(11)
                setPadding(pad, pad, pad, pad)
            }
            addView(
                icon,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        // Bottom Auto Play / Stop Pill (tap -> start/stop auto, long-press -> switch Full/Semi)
        val autoPill = TextView(themedContext).apply {
            text = "▶ FULL"
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(5), dp(9), dp(5))
            elevation = dp(6).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        // Live status mini-chip (shown only while Auto is running)
        val statusChip = TextView(themedContext).apply {
            text = ""
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFFFFF"))
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(3), dp(7), dp(3))
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(9).toFloat()
                setColor(Color.parseColor("#CC141D2B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
        }

        wrapper.addView(shieldBtn)
        wrapper.addView(autoPill)
        wrapper.addView(statusChip)

        autoPillView = autoPill
        autoStatusPill = statusChip

        // Drag helper shared by shield button
        val touchSlop = ViewConfiguration.get(themedContext).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var dragging = false

        shieldBtn.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = bubbleParams.x
                    initialY = bubbleParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        bubbleParams.x = initialX + dx
                        bubbleParams.y = initialY + dy
                        if (bubbleAttached) {
                            try { windowManager.updateViewLayout(bubbleView, bubbleParams) } catch (_: Exception) {}
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        expandPopup()
                    } else {
                        val curW = resources.displayMetrics.widthPixels
                        val curH = resources.displayMetrics.heightPixels
                        val w = wrapper.width.coerceAtLeast(bubbleSize)
                        bubbleParams.x = if (bubbleParams.x + w / 2 < curW / 2) {
                            edgeMargin
                        } else {
                            curW - w - edgeMargin
                        }
                        bubbleParams.y = bubbleParams.y.coerceIn(dp(44), curH - dp(120))
                        if (bubbleAttached) {
                            try { windowManager.updateViewLayout(bubbleView, bubbleParams) } catch (_: Exception) {}
                        }
                    }
                    true
                }
                else -> false
            }
        }

        autoPill.setOnClickListener {
            AutoLoginAccessibilityService.toggleAuto(this)
            refreshBubbleAutoControls()
        }

        autoPill.setOnLongClickListener {
            val cur = PrefsStore.getAutoMode(this)
            val next = if (cur == PrefsStore.MODE_FULL) PrefsStore.MODE_SEMI else PrefsStore.MODE_FULL
            PrefsStore.setAutoMode(this, next)
            Toast.makeText(
                this,
                if (next == PrefsStore.MODE_FULL) "Switched to Full Auto" else "Switched to Semi-Auto",
                Toast.LENGTH_SHORT
            ).show()
            refreshBubbleAutoControls()
            true
        }

        bubbleView = wrapper
    }

    private fun refreshBubbleAutoControls() {
        val pill = autoPillView ?: return
        val chip = autoStatusPill ?: return
        val running = AutoLoginAccessibilityService.isAutoRunning
        val mode = PrefsStore.getAutoMode(this)

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            if (running) {
                setColor(Color.parseColor("#EF4444"))
                setStroke(dp(1), Color.parseColor("#FFFFFF"))
            } else {
                setColor(Color.parseColor("#FFFFFF"))
                setStroke(dp(2), Color.parseColor("#14C3A8"))
            }
        }
        pill.background = bg

        if (running) {
            pill.text = "■ STOP"
            pill.setTextColor(Color.parseColor("#FFFFFF"))
            val st = AutoLoginAccessibilityService.statusText
            if (st.isNotBlank()) {
                chip.text = st
                chip.visibility = View.VISIBLE
            } else {
                chip.visibility = View.GONE
            }
        } else {
            pill.text = if (mode == PrefsStore.MODE_SEMI) "▶ SEMI" else "▶ FULL"
            pill.setTextColor(Color.parseColor("#0D8F7B"))
            chip.visibility = View.GONE
        }
    }

    // ---------------------------------------------------------
    // 2. Expandable Floating Popup Window
    // ---------------------------------------------------------
    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createPopupView() {
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val popupW = (screenW * 0.92f).toInt().coerceAtMost(dp(440))
        val popupH = (screenH * 0.66f).toInt().coerceAtLeast(dp(390))

        popupParams = WindowManager.LayoutParams(
            popupW,
            popupH,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - popupW) / 2
            y = (screenH - popupH) / 2 - dp(20)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        val radiusPx = dp(24).toFloat()
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(Color.parseColor("#F3F8FC"))
            setStroke(dp(1), Color.parseColor("#CBE2F4"))
        }

        val root = object : LinearLayout(themedContext) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    minimizePopup()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = dp(14).toFloat()
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
            clipToOutline = true
        }

        val topBar = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#FFFFFF"))
            setPadding(dp(14), dp(10), dp(10), dp(10))
        }

        val shieldIcon = ImageView(themedContext).apply {
            setImageResource(R.drawable.ic_shield_bubble)
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                marginEnd = dp(9)
            }
        }

        val titleText = TextView(themedContext).apply {
            text = "IG Quick Copy"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#141D2B"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val minBtnBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor("#E8F5FD"))
        }
        val minBtn = TextView(themedContext).apply {
            text = "—"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1B86C4"))
            gravity = Gravity.CENTER
            background = minBtnBg
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(32)).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { minimizePopup() }
        }

        val closeBtnBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor("#FDE8E9"))
        }
        val closeBtn = TextView(themedContext).apply {
            text = "×"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#C8323B"))
            gravity = Gravity.CENTER
            background = closeBtnBg
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(32))
            setOnClickListener { stopSelf() }
        }

        topBar.addView(shieldIcon)
        topBar.addView(titleText)
        topBar.addView(minBtn)
        topBar.addView(closeBtn)

        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        topBar.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = popupParams.x
                    startY = popupParams.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    popupParams.x = startX + (event.rawX - touchStartX).toInt()
                    popupParams.y = startY + (event.rawY - touchStartY).toInt()
                    if (popupAttached) {
                        try { windowManager.updateViewLayout(popupContainer, popupParams) } catch (_: Exception) {}
                    }
                    true
                }
                else -> false
            }
        }

        val divider = View(themedContext).apply {
            setBackgroundColor(Color.parseColor("#E4EFF8"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        }

        val webView = WebView(themedContext).apply {
            setBackgroundColor(Color.parseColor("#F3F8FC"))
            isFocusable = true
            isFocusableInTouchMode = true
            overScrollMode = WebView.OVER_SCROLL_NEVER

            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false

            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(PopupBridge(this@FloatingPopupService, this), "AndroidBridge")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        webView.loadUrl("file:///android_asset/index.html?mode=popup")

        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(divider)
        root.addView(webView)

        popupWebView = webView
        popupContainer = root
    }

    private fun showBubble() {
        val v = bubbleView ?: return
        if (!bubbleAttached) {
            try {
                windowManager.addView(v, bubbleParams)
                bubbleAttached = true
            } catch (_: Exception) {}
        }
    }

    private fun detachBubble() {
        val v = bubbleView ?: return
        if (bubbleAttached) {
            try { windowManager.removeView(v) } catch (_: Exception) {}
            bubbleAttached = false
        }
    }

    private fun expandPopup() {
        val v = popupContainer ?: return
        detachBubble()
        if (!popupAttached) {
            try {
                windowManager.addView(v, popupParams)
                popupAttached = true
                popupWebView?.post {
                    popupWebView?.evaluateJavascript(
                        "window.refreshFromNative && window.refreshFromNative();",
                        null
                    )
                }
                if (System.currentTimeMillis() - LicenseManager.lastCheckTimeMs > 60_000L) {
                    checkLicenseOrStop()
                }
            } catch (_: Exception) {
                showBubble()
            }
        }
    }

    private fun detachPopup() {
        val v = popupContainer ?: return
        if (popupAttached) {
            try { windowManager.removeView(v) } catch (_: Exception) {}
            popupAttached = false
        }
    }

    fun minimizePopup() {
        mainHandler.post {
            detachPopup()
            showBubble()
            refreshBubbleAutoControls()
        }
    }

    class PopupBridge(
        private val service: FloatingPopupService,
        private val webView: WebView
    ) {
        @JavascriptInterface
        fun copyText(text: String): Boolean {
            return try {
                val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("IG Quick Copy", text))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun readClipboard(): String {
            return try {
                val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = clipboard.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(service)?.toString() ?: ""
                } else ""
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun vibrateLight() {
            webView.post {
                webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }

        @JavascriptInterface
        fun saveData(json: String) {
            PrefsStore.saveAccounts(service.applicationContext, json)
        }

        @JavascriptInterface
        fun loadData(): String = PrefsStore.loadAccounts(service.applicationContext)

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean {
            return AutoLoginAccessibilityService.isEnabledInSettings(service.applicationContext)
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            service.mainHandler.post {
                service.minimizePopup()
                AutoLoginAccessibilityService.openSettings(service)
            }
        }

        @JavascriptInterface
        fun getAutoMode(): String = PrefsStore.getAutoMode(service.applicationContext)

        @JavascriptInterface
        fun setAutoMode(mode: String) {
            PrefsStore.setAutoMode(service.applicationContext, mode)
        }

        @JavascriptInterface
        fun isAutoRunning(): Boolean = AutoLoginAccessibilityService.isAutoRunning

        @JavascriptInterface
        fun getAutoStatusText(): String = AutoLoginAccessibilityService.statusText

        @JavascriptInterface
        fun toggleAuto() {
            service.mainHandler.post {
                val started = AutoLoginAccessibilityService.toggleAuto(service)
                if (started) {
                    service.minimizePopup()
                }
            }
        }

        @JavascriptInterface
        fun on2faCopied(code: String) {
            service.mainHandler.post {
                service.minimizePopup()
                Toast.makeText(service.applicationContext, "2FA Copied: $code", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun minimizePopup() {
            service.minimizePopup()
        }

        @JavascriptInterface
        fun stopPopup() {
            service.mainHandler.post { service.stopSelf() }
        }
    }
}
