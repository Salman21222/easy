package com.salmanstudio.igquickcopy

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pageLoaded = false

    private val syncReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!::webView.isInitialized) return
            when (intent?.action) {
                PrefsStore.ACTION_DATA_UPDATED -> {
                    webView.post {
                        webView.evaluateJavascript("window.refreshFromNative && window.refreshFromNative();", null)
                    }
                }
                PrefsStore.ACTION_SERVICE_STATE -> {
                    webView.post {
                        webView.evaluateJavascript("window.updateOverlayStatus && window.updateOverlayStatus();", null)
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#F3F8FC")
        window.navigationBarColor = Color.parseColor("#F3F8FC")
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = true
        insetsController.isAppearanceLightNavigationBars = true

        webView = WebView(this).apply {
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

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageLoaded = true
                }
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(AndroidBridge(this@MainActivity, this), "AndroidBridge")
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")

        val filter = IntentFilter().apply {
            addAction(PrefsStore.ACTION_DATA_UPDATED)
            addAction(PrefsStore.ACTION_SERVICE_STATE)
        }
        ContextCompat.registerReceiver(this, syncReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized && pageLoaded) {
            webView.post {
                webView.evaluateJavascript("window.refreshFromNative && window.refreshFromNative();", null)
            }
            // Re-check license online if > 45 seconds passed or not currently approved
            val elapsed = System.currentTimeMillis() - LicenseManager.lastCheckTimeMs
            if (!LicenseManager.isCurrentlyApproved || elapsed > 45_000L) {
                runLicenseVerification()
            }
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(syncReceiver)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    fun runLicenseVerification() {
        LicenseManager.verifyAsync(this) { result ->
            if (!result.allowed && FloatingPopupService.isRunning) {
                stopService(Intent(this, FloatingPopupService::class.java))
            }
            if (::webView.isInitialized) {
                val jsonPayload = result.toJsonString()
                webView.post {
                    webView.evaluateJavascript("window.onLicenseResult && window.onLicenseResult($jsonPayload);", null)
                }
            }
        }
    }

    fun startFloatingPopup() {
        if (!LicenseManager.isCurrentlyApproved) {
            Toast.makeText(this, "Access locked. Please verify Device ID first.", Toast.LENGTH_SHORT).show()
            runLicenseVerification()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Allow 'Display over other apps' for IG Quick Copy",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }

        val serviceIntent = Intent(this, FloatingPopupService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
        Toast.makeText(this, "Floating popup started!", Toast.LENGTH_SHORT).show()
        webView.postDelayed({
            webView.evaluateJavascript("window.updateOverlayStatus && window.updateOverlayStatus();", null)
        }, 250)
    }

    fun stopFloatingPopup() {
        stopService(Intent(this, FloatingPopupService::class.java))
        Toast.makeText(this, "Floating popup stopped", Toast.LENGTH_SHORT).show()
        webView.postDelayed({
            webView.evaluateJavascript("window.updateOverlayStatus && window.updateOverlayStatus();", null)
        }, 250)
    }

    class AndroidBridge(
        private val activity: MainActivity,
        private val webView: WebView
    ) {
        @JavascriptInterface
        fun getDeviceId(): String {
            return LicenseManager.getDeviceId(activity.applicationContext)
        }

        @JavascriptInterface
        fun verifyAccess() {
            activity.runOnUiThread { activity.runLicenseVerification() }
        }

        @JavascriptInterface
        fun copyText(text: String): Boolean {
            return try {
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("IG Quick Copy", text))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun readClipboard(): String {
            return try {
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = clipboard.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(activity)?.toString() ?: ""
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
            PrefsStore.saveAccounts(activity.applicationContext, json)
        }

        @JavascriptInterface
        fun loadData(): String {
            return PrefsStore.loadAccounts(activity.applicationContext)
        }

        @JavascriptInterface
        fun hasOverlayPermission(): Boolean {
            return Settings.canDrawOverlays(activity)
        }

        @JavascriptInterface
        fun isPopupRunning(): Boolean {
            return FloatingPopupService.isRunning
        }

        @JavascriptInterface
        fun startPopup() {
            activity.runOnUiThread { activity.startFloatingPopup() }
        }

        @JavascriptInterface
        fun stopPopup() {
            activity.runOnUiThread { activity.stopFloatingPopup() }
        }

        @JavascriptInterface
        fun on2faCopied(code: String) {
            activity.runOnUiThread {
                Toast.makeText(activity, "2FA Copied: $code", Toast.LENGTH_SHORT).show()
                activity.moveTaskToBack(true)
            }
        }
    }
}
