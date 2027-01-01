package com.salmanstudio.igquickcopy

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.util.Locale

class AutoLoginAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoLoginAccessibilityService? = null
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var isAutoRunning: Boolean = false
            private set

        @Volatile
        var statusText: String = ""
            private set

        fun isEnabledInSettings(context: Context): Boolean {
            if (isConnected) return true
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val target = "${context.packageName}/${AutoLoginAccessibilityService::class.java.name}"
                val shortTarget = "${context.packageName}/.AutoLoginAccessibilityService"
                enabled.contains(target, ignoreCase = true) ||
                    enabled.contains(shortTarget, ignoreCase = true)
            } catch (_: Exception) {
                false
            }
        }

        fun openSettings(context: Context) {
            Toast.makeText(
                context,
                "Enable 'IG Quick Copy Auto' in Accessibility Settings",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun toggleAuto(context: Context): Boolean {
            val svc = instance
            if (svc == null || !isConnected) {
                openSettings(context)
                return false
            }
            if (isAutoRunning) {
                svc.stopAuto("Auto stopped")
                return false
            }
            if (!LicenseManager.isCurrentlyApproved) {
                Toast.makeText(context, "Access locked. Verify Device ID first.", Toast.LENGTH_SHORT).show()
                return false
            }
            if (PrefsStore.getNextPendingAccount(context) == null) {
                Toast.makeText(context, "No pending accounts in list!", Toast.LENGTH_SHORT).show()
                return false
            }
            svc.startAuto()
            return true
        }

        fun stopAutoExternal(context: Context, reason: String? = null) {
            val svc = instance
            if (svc != null && isAutoRunning) {
                svc.stopAuto(reason)
            } else {
                isAutoRunning = false
                statusText = ""
                PrefsStore.notifyAutoState(context)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val sessionSkippedIds = LinkedHashSet<String>()

    private var activeAccount: AccountItem? = null
    private var userFilled = false
    private var passFilled = false
    private var loginClicked = false
    private var loginClickedAt = 0L
    private var loginSubmitAttempts = 0

    private var totpFilled = false
    private var totpClicked = false
    private var totpClickedAt = 0L
    private var totpSubmitAttempts = 0

    private var waitingForLoginFinish = false
    private var cooldownUntil = 0L
    private var lastProgressAt = 0L
    private var lastStateTag = ""

    private data class NodeSnap(
        val node: AccessibilityNodeInfo,
        val text: String,
        val desc: String,
        val hint: String,
        val className: String,
        val isEditable: Boolean,
        val isPassword: Boolean,
        val isClickable: Boolean,
        val isEnabled: Boolean,
        val bounds: Rect
    ) {
        val labelLower: String
            get() = "$text $desc $hint".trim().lowercase(Locale.US)

        val exactTextLower: String
            get() = text.trim().lowercase(Locale.US)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isAutoRunning) return
            try {
                runTick()
            } catch (_: Exception) {
                // Keep loop resilient across transient window changes
            }
            if (isAutoRunning) {
                handler.postDelayed(this, 650L)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isConnected = true
        PrefsStore.notifyAutoState(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Driven cleanly by periodic tickRunnable while isAutoRunning is true
    }

    override fun onInterrupt() {
        stopAuto(null)
    }

    override fun onDestroy() {
        stopAuto(null)
        isConnected = false
        if (instance === this) instance = null
        PrefsStore.notifyAutoState(this)
        super.onDestroy()
    }

    fun startAuto() {
        handler.post {
            sessionSkippedIds.clear()
            resetAccountProgress()
            activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
            if (activeAccount == null) {
                Toast.makeText(this, "No pending accounts to run", Toast.LENGTH_SHORT).show()
                return@post
            }
            isAutoRunning = true
            cooldownUntil = 0L
            lastProgressAt = System.currentTimeMillis()
            val mode = PrefsStore.getAutoMode(this)
            val modeTag = if (mode == PrefsStore.MODE_SEMI) "Semi" else "Full"
            updateStatus("$modeTag #${activeAccount!!.index}")
            Toast.makeText(this, "$modeTag Auto Started (#${activeAccount!!.index})", Toast.LENGTH_SHORT).show()
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed(tickRunnable, 400L)
        }
    }

    fun stopAuto(toastMsg: String?) {
        handler.post {
            isAutoRunning = false
            handler.removeCallbacks(tickRunnable)
            resetAccountProgress()
            activeAccount = null
            statusText = ""
            PrefsStore.notifyAutoState(this)
            if (!toastMsg.isNullOrBlank()) {
                Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun resetAccountProgress() {
        userFilled = false
        passFilled = false
        loginClicked = false
        loginClickedAt = 0L
        loginSubmitAttempts = 0
        totpFilled = false
        totpClicked = false
        totpClickedAt = 0L
        totpSubmitAttempts = 0
        waitingForLoginFinish = false
    }

    private fun updateStatus(tag: String) {
        if (statusText != tag) {
            statusText = tag
            PrefsStore.notifyAutoState(this)
        }
    }

    private fun setCooldown(ms: Long) {
        cooldownUntil = System.currentTimeMillis() + ms
    }

    private fun markProgress(tag: String) {
        lastProgressAt = System.currentTimeMillis()
        lastStateTag = tag
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------
    // Main Automation State Machine Tick
    // ---------------------------------------------------------
    private fun runTick() {
        val now = System.currentTimeMillis()
        if (now < cooldownUntil) return

        if (!LicenseManager.isCurrentlyApproved) {
            stopAuto("Access locked")
            return
        }

        val mode = PrefsStore.getAutoMode(this)
        val nodes = collectForeignNodes()
        if (nodes.isEmpty()) return

        // Build fast text lookups
        val allTextsLower = nodes.map { it.labelLower }.filter { it.isNotEmpty() }
        fun hasAny(vararg needles: String): Boolean {
            return allTextsLower.any { txt -> needles.any { n -> txt.contains(n) } }
        }

        val isWarmingOrConnecting = hasAny(
            "warming up",
            "preparing environment",
            "connecting to instagram",
            "please wait"
        )
        val isCoinstaHome = (hasAny("daily statistics", "ai miner") ||
            (hasAny("posts") && hasAny("followers") && hasAny("following"))) &&
            !hasAny("account manager") && !isWarmingOrConnecting
        val isAccountManager = hasAny("account manager")
        val isNewAccountDialog = hasAny("new account") && hasAny("logged out from the current account")
        val isSelectLoginMethod = hasAny("select login method")
        val isAccountSetupOverlay = hasAny("account setup") && hasAny("calculate code")
        val isIgLanding = (hasAny("open instagram") || hasAny("log in or sign up")) &&
            !hasAny("username, email or mobile number")

        val is2faScreen = hasAny(
            "go to your authentication",
            "enter the 6-digit code",
            "two-factor authentication",
            "trust this device"
        )
        val isLoginForm = hasAny("username, email or mobile number") ||
            (hasAny("forgot password") && nodes.count { it.isEditable } >= 2)

        // ---------------------------------------------------------
        // 0. Check if we finished a login and returned to Coinsta
        // ---------------------------------------------------------
        if (waitingForLoginFinish && (isCoinstaHome || isAccountManager || isWarmingOrConnecting)) {
            val finished = activeAccount
            if (finished != null) {
                PrefsStore.markAccountDone(this, finished.id)
                Toast.makeText(this, "Done #${finished.index}: ${finished.user}", Toast.LENGTH_SHORT).show()
            }
            resetAccountProgress()
            activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
            markProgress("login_done")

            if (activeAccount == null) {
                stopAuto("All pending accounts completed!")
                return
            }
            if (mode == PrefsStore.MODE_SEMI) {
                updateStatus("Semi #${activeAccount!!.index}")
                setCooldown(1200L)
                return
            } else {
                updateStatus("Next #${activeAccount!!.index}")
                setCooldown(1500L)
                return
            }
        }

        // Ensure we have an active pending account
        val acc = activeAccount ?: PrefsStore.getNextPendingAccount(this, sessionSkippedIds)?.also {
            activeAccount = it
        }
        if (acc == null) {
            stopAuto("All pending accounts completed!")
            return
        }

        // ---------------------------------------------------------
        // 1. Check for Instagram Login / Account Errors
        // ---------------------------------------------------------
        if ((isLoginForm || is2faScreen) && (loginClicked || totpClicked)) {
            val errorDetected = hasAny(
                "password was incorrect",
                "incorrect password",
                "suspended your account",
                "account has been disabled",
                "couldn't find an account",
                "check the security code",
                "enter a valid",
                "we noticed unusual",
                "confirm it's you"
            )
            if (errorDetected) {
                sessionSkippedIds.add(acc.id)
                Toast.makeText(this, "Error on #${acc.index} (${acc.user}) - Skipping", Toast.LENGTH_LONG).show()
                resetAccountProgress()
                activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
                markProgress("error_skip")
                if (activeAccount == null) {
                    stopAuto("No more pending accounts")
                    return
                }
                if (mode == PrefsStore.MODE_FULL) {
                    // Navigate back to Coinsta to start next account cleanly
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    setCooldown(1800L)
                } else {
                    updateStatus("Skip -> #${activeAccount!!.index}")
                    setCooldown(2000L)
                }
                return
            }
        }

        // ---------------------------------------------------------
        // 2. Dismiss Coinsta's built-in "Account Setup" floating overlay
        // ---------------------------------------------------------
        if (isAccountSetupOverlay) {
            updateStatus("Hide Setup")
            val setupNode = nodes.firstOrNull { it.labelLower.contains("account setup") }
            val minBtn = nodes.firstOrNull { n ->
                val t = n.text.trim()
                val sameRow = setupNode == null || kotlin.math.abs(n.bounds.centerY() - setupNode.bounds.centerY()) < dp(48)
                sameRow && (t == "-" || t == "–" || t == "—" || n.desc.lowercase(Locale.US).contains("min"))
            }
            if (minBtn != null) {
                clickNodeOrBounds(minBtn)
            } else if (setupNode != null) {
                // Tap the top-right minimize circle of Coinsta's Account Setup card
                val screenW = resources.displayMetrics.widthPixels
                val tapX = (screenW * 0.76f).coerceAtMost((screenW - dp(36)).toFloat())
                tapPoint(tapX, setupNode.bounds.centerY().toFloat())
            }
            markProgress("dismiss_setup")
            setCooldown(750L)
            return
        }

        // ---------------------------------------------------------
        // 3. Instagram 2FA Screen ("Go to your authentication")
        // ---------------------------------------------------------
        if (is2faScreen) {
            val codeField = findCodeField(nodes)
            if (!totpFilled) {
                if (codeField == null) return
                val secLeft = TotpGenerator.secondsRemaining()
                if (secLeft <= 2) {
                    updateStatus("#${acc.index} Wait 2FA")
                    markProgress("wait_fresh_totp")
                    setCooldown(1200L)
                    return
                }
                val code = TotpGenerator.generate(acc.secret)
                if (code.length != 6) {
                    sessionSkippedIds.add(acc.id)
                    Toast.makeText(this, "Invalid 2FA key for #${acc.index}", Toast.LENGTH_LONG).show()
                    resetAccountProgress()
                    activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
                    setCooldown(1200L)
                    return
                }
                updateStatus("#${acc.index} 2FA")
                fillEditField(codeField, code)
                totpFilled = true
                markProgress("totp_filled")
                setCooldown(750L)
                return
            }

            // Verify code actually stuck before clicking Continue
            if (codeField != null && !isFieldPopulated(codeField, expectedHintWords = listOf("code"))) {
                totpFilled = false
                setCooldown(500L)
                return
            }

            if (!totpClicked || (now - totpClickedAt > 4500L && totpSubmitAttempts < 2)) {
                val continueBtn = findButtonByExactText(nodes, "continue")
                if (continueBtn != null && continueBtn.isEnabled) {
                    updateStatus("#${acc.index} Submit")
                    clickNodeOrBounds(continueBtn)
                    totpClicked = true
                    totpClickedAt = now
                    totpSubmitAttempts++
                    waitingForLoginFinish = true
                    markProgress("totp_submit")
                    setCooldown(1800L)
                    return
                }
            }
            return
        }

        // ---------------------------------------------------------
        // 4. Instagram Login Form (Username + Password + Log in)
        // ---------------------------------------------------------
        if (isLoginForm) {
            // In Semi-Auto, if user already finished previous account and manually opened a fresh blank login screen
            if (waitingForLoginFinish && mode == PrefsStore.MODE_SEMI) {
                PrefsStore.markAccountDone(this, acc.id)
                resetAccountProgress()
                activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
                setCooldown(700L)
                return
            }

            val editFields = nodes.filter { it.isEditable && it.bounds.width() > dp(80) && it.bounds.height() > dp(20) }
                .sortedBy { it.bounds.top }

            val userField = editFields.firstOrNull {
                it.labelLower.contains("username") || it.labelLower.contains("email") || it.labelLower.contains("mobile")
            } ?: editFields.firstOrNull()

            val passField = editFields.firstOrNull {
                it !== userField && (it.isPassword || it.labelLower.contains("password"))
            } ?: editFields.getOrNull(1)

            if (userField == null || passField == null) return

            if (!userFilled) {
                updateStatus("#${acc.index} User")
                fillEditField(userField, acc.user)
                userFilled = true
                markProgress("user_filled")
                setCooldown(750L)
                return
            }

            if (!passFilled) {
                updateStatus("#${acc.index} Pass")
                fillEditField(passField, acc.pass)
                passFilled = true
                markProgress("pass_filled")
                setCooldown(750L)
                return
            }

            if (!loginClicked || (now - loginClickedAt > 5000L && loginSubmitAttempts < 2)) {
                val loginBtn = findButtonByExactText(nodes, "log in")
                if (loginBtn != null && loginBtn.isEnabled) {
                    updateStatus("#${acc.index} Login")
                    clickNodeOrBounds(loginBtn)
                    loginClicked = true
                    loginClickedAt = now
                    loginSubmitAttempts++
                    markProgress("login_click")
                    setCooldown(2000L)
                    return
                }
            }
            return
        }

        // ---------------------------------------------------------
        // 5. Instagram Landing Page ("Open Instagram" / "Log in or sign up")
        // ---------------------------------------------------------
        if (isIgLanding) {
            updateStatus("#${acc.index} Log in")
            val exactLogin = findButtonByExactText(nodes, "log in")
            if (exactLogin != null) {
                clickNodeOrBounds(exactLogin)
            } else {
                val combo = nodes.firstOrNull { it.labelLower.contains("log in or sign up") }
                if (combo != null) {
                    // "Log in" is on the left ~22% of "Log in or sign up"
                    val tapX = combo.bounds.left + combo.bounds.width() * 0.22f
                    val tapY = combo.bounds.centerY().toFloat()
                    tapPoint(tapX, tapY)
                }
            }
            markProgress("ig_landing")
            setCooldown(1300L)
            return
        }

        // ---------------------------------------------------------
        // 6. FULL AUTO ONLY — Coinsta Navigation Steps
        // ---------------------------------------------------------
        if (mode != PrefsStore.MODE_FULL) {
            updateStatus("Semi #${acc.index}")
            return
        }

        if (isWarmingOrConnecting) {
            updateStatus("#${acc.index} Wait...")
            markProgress("loading")
            setCooldown(1000L)
            return
        }

        // 6a. "New Account" confirmation dialog -> CONTINUE
        if (isNewAccountDialog) {
            val cont = findButtonByExactText(nodes, "continue")
            if (cont != null) {
                updateStatus("#${acc.index} Confirm")
                clickNodeOrBounds(cont)
                markProgress("new_acc_confirm")
                setCooldown(1200L)
            }
            return
        }

        // 6b. "Select Login Method" screen -> Continue
        if (isSelectLoginMethod) {
            val cont = findButtonByExactText(nodes, "continue")
            if (cont != null) {
                updateStatus("#${acc.index} Engine")
                clickNodeOrBounds(cont)
                markProgress("select_method")
                setCooldown(1400L)
            }
            return
        }

        // 6c. "Account Manager" screen -> + ADD
        if (isAccountManager) {
            val addBtn = findButtonByExactText(nodes, "add")
                ?: nodes.firstOrNull { it.labelLower.contains("add") && it.bounds.top < resources.displayMetrics.heightPixels * 0.45f }
            if (addBtn != null) {
                updateStatus("#${acc.index} +ADD")
                clickNodeOrBounds(addBtn)
                markProgress("click_add")
                setCooldown(1100L)
            }
            return
        }

        // 6d. Coinsta Home Screen -> tap "+ username" pill above POSTS / FOLLOWERS
        if (isCoinstaHome) {
            updateStatus("#${acc.index} Switch")
            val screenH = resources.displayMetrics.heightPixels
            val screenW = resources.displayMetrics.widthPixels

            val followersNode = nodes.firstOrNull { it.exactTextLower == "followers" }
            val plusPill = nodes.firstOrNull { n ->
                val t = n.text.trim()
                t.startsWith("+") &&
                    !t.equals("+1", ignoreCase = true) &&
                    n.bounds.top in dp(60)..(screenH * 0.36f).toInt()
            }

            if (plusPill != null) {
                clickNodeOrBounds(plusPill)
            } else if (followersNode != null) {
                val tapX = followersNode.bounds.centerX().toFloat()
                val tapY = (followersNode.bounds.top - dp(58)).toFloat().coerceAtLeast(dp(110).toFloat())
                tapPoint(tapX, tapY)
            } else {
                tapPoint(screenW * 0.50f, screenH * 0.245f)
            }
            markProgress("coinsta_home_pill")
            setCooldown(1200L)
            return
        }

        // Safety timeout: pause if stuck on an unknown screen for > 35 seconds
        if (now - lastProgressAt > 35_000L && lastStateTag.isNotEmpty()) {
            stopAuto("Auto paused (timeout)")
        }
    }

    // ---------------------------------------------------------
    // Node Traversal & Interaction Helpers
    // ---------------------------------------------------------
    private fun collectForeignNodes(): List<NodeSnap> {
        val result = ArrayList<NodeSnap>(96)
        val seenRoots = HashSet<AccessibilityNodeInfo>()
        val myPkg = packageName

        try {
            val winList = windows
            if (winList != null && winList.isNotEmpty()) {
                // Sort highest layer first so dialogs/popups appear first
                val sorted = winList.sortedByDescending { it.layer }
                for (w in sorted) {
                    if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                    val root = w.root ?: continue
                    val pkg = root.packageName?.toString() ?: ""
                    if (pkg == myPkg || pkg == "com.android.systemui") continue
                    if (seenRoots.add(root)) {
                        traverse(root, result, 0)
                    }
                }
            }
        } catch (_: Exception) {}

        if (result.isEmpty()) {
            val active = rootInActiveWindow
            if (active != null) {
                val pkg = active.packageName?.toString() ?: ""
                if (pkg != myPkg && pkg != "com.android.systemui") {
                    traverse(active, result, 0)
                }
            }
        }
        return result
    }

    private fun traverse(node: AccessibilityNodeInfo, out: MutableList<NodeSnap>, depth: Int) {
        if (depth > 35 || out.size > 450) return
        if (!node.isVisibleToUser) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val txt = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString() ?: ""
        } else {
            ""
        }
        val cls = node.className?.toString() ?: ""
        val editable = node.isEditable || cls.endsWith("EditText")

        if (txt.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || editable || node.isClickable) {
            out.add(
                NodeSnap(
                    node = node,
                    text = txt,
                    desc = desc,
                    hint = hint,
                    className = cls,
                    isEditable = editable,
                    isPassword = node.isPassword,
                    isClickable = node.isClickable,
                    isEnabled = node.isEnabled,
                    bounds = bounds
                )
            )
        }

        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            traverse(child, out, depth + 1)
        }
    }

    private fun findButtonByExactText(nodes: List<NodeSnap>, exactLower: String): NodeSnap? {
        return nodes.firstOrNull {
            (it.exactTextLower == exactLower || it.desc.trim().lowercase(Locale.US) == exactLower) &&
                it.bounds.width() > 0 && it.bounds.height() > 0
        }
    }

    private fun findCodeField(nodes: List<NodeSnap>): NodeSnap? {
        val editables = nodes.filter { it.isEditable && it.bounds.width() > dp(60) }
        return editables.firstOrNull { it.labelLower.contains("code") } ?: editables.firstOrNull()
    }

    private fun isFieldPopulated(snap: NodeSnap, expectedHintWords: List<String>): Boolean {
        val t = snap.text.trim()
        if (t.isEmpty()) return false
        val low = t.lowercase(Locale.US)
        if (snap.hint.isNotEmpty() && low == snap.hint.trim().lowercase(Locale.US)) return false
        for (hw in expectedHintWords) {
            if (low == hw) return false
        }
        return true
    }

    private fun fillEditField(snap: NodeSnap, value: String) {
        // 1. Copy target value to clipboard for real WebView React paste event
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ig_auto", value))
        } catch (_: Exception) {}

        // 2. Focus & click the EditText
        snap.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!snap.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            tapPoint(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat())
        }

        // 3. Clear existing text if any, then ACTION_PASTE (with ACTION_SET_TEXT fallback)
        handler.postDelayed({
            try {
                // Select all if non-empty
                val existingLen = snap.node.text?.length ?: 0
                if (existingLen > 0) {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                    }
                    snap.node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }

                val pasted = snap.node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                if (!pasted) {
                    val setArgs = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                    }
                    snap.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
                } else {
                    // Double-check after 220ms: if WebView ignored paste, apply ACTION_SET_TEXT
                    handler.postDelayed({
                        try {
                            snap.node.refresh()
                            val after = snap.node.text?.toString()?.trim() ?: ""
                            if (after.isEmpty() || after.equals(snap.hint, ignoreCase = true)) {
                                val setArgs = Bundle().apply {
                                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                                }
                                snap.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
                            }
                        } catch (_: Exception) {}
                    }, 220L)
                }
            } catch (_: Exception) {}
        }, 180L)
    }

    private fun clickNodeOrBounds(snap: NodeSnap) {
        var cur: AccessibilityNodeInfo? = snap.node
        var hops = 0
        while (cur != null && hops < 4) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return
            }
            cur = cur.parent
            hops++
        }
        if (snap.bounds.width() > 0 && snap.bounds.height() > 0) {
            tapPoint(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat())
        }
    }

    private fun tapPoint(x: Float, y: Float) {
        val safeX = x.coerceIn(2f, (resources.displayMetrics.widthPixels - 2).toFloat())
        val safeY = y.coerceIn(2f, (resources.displayMetrics.heightPixels - 2).toFloat())
        val path = Path().apply { moveTo(safeX, safeY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
