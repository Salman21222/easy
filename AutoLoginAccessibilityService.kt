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
import kotlin.math.abs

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
            if (PrefsStore.getNextPendingAccount(context) == null) {
                Toast.makeText(context, "No pending accounts in list!", Toast.LENGTH_SHORT).show()
                return false
            }
            if (!LicenseManager.isCurrentlyApproved) {
                Toast.makeText(context, "Verifying license...", Toast.LENGTH_SHORT).show()
                LicenseManager.verifyAsync(context) { res ->
                    if (res.allowed) {
                        instance?.startAuto()
                    } else {
                        Toast.makeText(context, "Access locked. Verify Device ID first.", Toast.LENGTH_SHORT).show()
                    }
                }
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
    private var igLandingAttempts = 0

    private var userFillAttempts = 0
    private var passFillAttempts = 0
    private var passFilledOk = false
    private var loginClicked = false
    private var loginClickedAt = 0L
    private var loginSubmitAttempts = 0

    private var totpFillAttempts = 0
    private var totpFilledOk = false
    private var totpClicked = false
    private var totpClickedAt = 0L
    private var totpSubmitAttempts = 0

    private var setupDismissAttempts = 0
    private var waitingForLoginFinish = false
    private var cooldownUntil = 0L
    private var lastProgressAt = 0L

    private data class NodeSnap(
        val node: AccessibilityNodeInfo,
        val text: String,
        val desc: String,
        val hint: String,
        val viewId: String,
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

        val exactDescLower: String
            get() = desc.trim().lowercase(Locale.US)

        val area: Long
            get() = bounds.width().toLong().coerceAtLeast(1L) * bounds.height().toLong().coerceAtLeast(1L)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isAutoRunning) return
            try {
                runTick()
            } catch (_: Exception) {}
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
        // Driven by tickRunnable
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
            handler.postDelayed(tickRunnable, 350L)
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
        igLandingAttempts = 0
        userFillAttempts = 0
        passFillAttempts = 0
        passFilledOk = false
        loginClicked = false
        loginClickedAt = 0L
        loginSubmitAttempts = 0
        totpFillAttempts = 0
        totpFilledOk = false
        totpClicked = false
        totpClickedAt = 0L
        totpSubmitAttempts = 0
        setupDismissAttempts = 0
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

    private fun markProgress() {
        lastProgressAt = System.currentTimeMillis()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------
    // Main Screen-Driven State Machine
    // ---------------------------------------------------------
    private fun runTick() {
        val now = System.currentTimeMillis()
        if (now < cooldownUntil) return

        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val mode = PrefsStore.getAutoMode(this)

        val nodes = collectForeignNodes(screenW, screenH)
        if (nodes.isEmpty()) {
            updateStatus("No Screen")
            return
        }

        val allTextsLower = nodes.map { it.labelLower }.filter { it.isNotEmpty() }
        fun hasAny(vararg needles: String): Boolean {
            return allTextsLower.any { txt -> needles.any { n -> txt.contains(n) } }
        }

        // Editable fields excluding browser URL bar & Coinsta Account Setup inputs
        val formInputs = nodes.filter { n ->
            n.isEditable &&
                n.bounds.width() > dp(60) &&
                n.bounds.height() > dp(16) &&
                n.bounds.top > (screenH * 0.12f).toInt() &&
                !n.labelLower.contains("instagram.com") &&
                !n.labelLower.contains("secret key") &&
                !n.labelLower.contains("base32") &&
                !n.labelLower.contains("suggested")
        }.sortedBy { it.bounds.top }

        val isWarmingOrConnecting = hasAny(
            "warming up",
            "preparing environment",
            "connecting to instagram",
            "please wait"
        )
        val isPostLoginRedirect = hasAny("deola=1")
        val isAccountManager = hasAny("account manager")
        val isNewAccountDialog = hasAny("new account") &&
            (hasAny("logged out from the current account") || hasAny("cancel"))
        val isSelectLoginMethod = hasAny("select login method") ||
            (hasAny("standard engine") && hasAny("advanced engine"))
        val isAccountSetupOverlay = hasAny("account setup") &&
            (hasAny("calculate code") || hasAny("authenticator code") || hasAny("secret key"))

        val isCoinstaHome = (hasAny("daily statistics", "ai miner", "profile information") ||
            (hasAny("posts") && hasAny("followers") && hasAny("following"))) &&
            !isAccountManager && !isWarmingOrConnecting && !isNewAccountDialog

        val isSaveLoginPrompt = hasAny("save your login info", "save info", "turn on notifications") &&
            hasAny("not now")

        val is2faScreen = hasAny(
            "go to your authentication",
            "enter the 6-digit code",
            "two-factor authentication",
            "trust this device",
            "try another way"
        )

        val isLoginForm = !is2faScreen && !isAccountSetupOverlay && (
            hasAny(
                "username, email or mobile number",
                "phone number, username, or email",
                "mobile number, username or email",
                "log into instagram"
            ) ||
            (hasAny("forgot password", "create new account") && formInputs.size >= 2) ||
            (hasAny("www.instagram.com") && formInputs.size >= 2 && hasAny("log in"))
        )

        val isIgLanding = !isLoginForm && !is2faScreen && !isAccountSetupOverlay && !isSaveLoginPrompt && (
            hasAny("open instagram", "share everyday moments", "log in or sign up", "full experience with the")
        )

        // ---------------------------------------------------------
        // 0. Mark Done when login finishes and Coinsta returns / redirects
        // ---------------------------------------------------------
        if (waitingForLoginFinish && (isPostLoginRedirect || isWarmingOrConnecting || isCoinstaHome || isAccountManager)) {
            val finished = activeAccount
            if (finished != null) {
                PrefsStore.markAccountDone(this, finished.id)
                Toast.makeText(this, "Done #${finished.index}: ${finished.user}", Toast.LENGTH_SHORT).show()
            }
            resetAccountProgress()
            activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
            markProgress()

            if (activeAccount == null) {
                stopAuto("All pending accounts completed!")
                return
            }
            updateStatus("Done -> #${activeAccount!!.index}")
            setCooldown(1500L)
            return
        }

        val acc = activeAccount ?: PrefsStore.getNextPendingAccount(this, sessionSkippedIds)?.also {
            activeAccount = it
        }
        if (acc == null) {
            stopAuto("All pending accounts completed!")
            return
        }

        // ---------------------------------------------------------
        // 1. Detect IG Wrong Password / Suspended / Checkpoint Errors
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
                "confirm it's you",
                "sorry, there was a problem"
            )
            if (errorDetected) {
                sessionSkippedIds.add(acc.id)
                Toast.makeText(this, "Skip #${acc.index} (${acc.user}): IG Error", Toast.LENGTH_LONG).show()
                resetAccountProgress()
                activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
                markProgress()
                if (activeAccount == null) {
                    stopAuto("No more pending accounts")
                    return
                }
                if (mode == PrefsStore.MODE_FULL) {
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
        // 2. Dismiss Coinsta's "Account Setup" floating box
        // ---------------------------------------------------------
        if (isAccountSetupOverlay) {
            updateStatus("Hide Setup")
            val setupNode = findSmallestContaining(nodes, "account setup", maxHeight = dp(120))
            val minBtn = nodes.filter { n ->
                val t = n.text.trim()
                val sameRow = setupNode == null || abs(n.bounds.centerY() - setupNode.bounds.centerY()) < dp(48)
                sameRow && (t == "-" || t == "–" || t == "—" || n.exactDescLower.contains("min") || n.exactDescLower.contains("close"))
            }.minByOrNull { it.area }

            if (setupDismissAttempts % 2 == 0 && minBtn != null) {
                clickNodeOrTap(minBtn, preferGesture = false)
            } else if (setupDismissAttempts % 2 == 0 && setupNode != null) {
                val tapX = (screenW * 0.76f).coerceAtMost((screenW - dp(32)).toFloat())
                tapPoint(tapX, setupNode.bounds.centerY().toFloat())
            } else {
                tapPoint(screenW * 0.92f, screenH * 0.72f)
            }
            setupDismissAttempts++
            markProgress()
            setCooldown(900L)
            return
        }

        // ---------------------------------------------------------
        // 2b. Dismiss Instagram "Save your login info?" / Notifications prompt
        // ---------------------------------------------------------
        if (isSaveLoginPrompt) {
            val notNow = findSmallestButtonByText(nodes, "not now", minTop = (screenH * 0.25f).toInt())
            if (notNow != null) {
                updateStatus("#${acc.index} Not Now")
                clickNodeOrTap(notNow, preferGesture = true)
                waitingForLoginFinish = true
                markProgress()
                setCooldown(1400L)
                return
            }
        }

        // ---------------------------------------------------------
        // 3. Instagram 2FA Screen ("Go to your authentication")
        //    BUTTON 3 FIX: Always use real gesture tapPoint FIRST on "Continue"
        // ---------------------------------------------------------
        if (is2faScreen) {
            igLandingAttempts = 0
            val codeField = formInputs.firstOrNull { it.labelLower.contains("code") } ?: formInputs.firstOrNull()
            if (codeField == null) {
                updateStatus("#${acc.index} Find 2FA")
                return
            }

            val currentCodeText = codeField.text.replace(Regex("[^0-9]"), "")
            val hasSixDigits = currentCodeText.length == 6

            if (!hasSixDigits && !totpFilledOk && totpFillAttempts < 3) {
                val secLeft = TotpGenerator.secondsRemaining()
                if (secLeft <= 2) {
                    updateStatus("#${acc.index} Wait 2FA")
                    markProgress()
                    setCooldown(1200L)
                    return
                }
                val code = TotpGenerator.generate(acc.secret)
                if (code.length != 6) {
                    sessionSkippedIds.add(acc.id)
                    Toast.makeText(this, "Invalid 2FA key on #${acc.index}", Toast.LENGTH_LONG).show()
                    resetAccountProgress()
                    activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
                    setCooldown(1200L)
                    return
                }
                totpFillAttempts++
                updateStatus("#${acc.index} Fill 2FA")
                fillEditFieldRobust(codeField, code) { ok ->
                    if (ok) totpFilledOk = true
                }
                markProgress()
                setCooldown(950L)
                return
            }

            if (!totpClicked || (now - totpClickedAt > 4200L && totpSubmitAttempts < 3)) {
                val continueBtn = findSmallestButtonByText(nodes, "continue", minTop = codeField.bounds.bottom)
                    ?: findSmallestButtonByText(nodes, "continue", minTop = (screenH * 0.25f).toInt())

                if (continueBtn != null) {
                    updateStatus("#${acc.index} 2FA Go")
                    // Attempt 0 & 2 -> real finger gesture tap; Attempt 1 -> ACTION_CLICK fallback
                    clickNodeOrTap(continueBtn, preferGesture = (totpSubmitAttempts % 2 == 0))
                    totpClicked = true
                    totpClickedAt = now
                    totpSubmitAttempts++
                    waitingForLoginFinish = true
                    markProgress()
                    setCooldown(2000L)
                    return
                } else if (totpSubmitAttempts == 0) {
                    // Fallback if "Continue" label wasn't exposed: tap centered above "Try another way"
                    val tryAnother = findSmallestContaining(nodes, "try another way", minTop = codeField.bounds.bottom)
                    if (tryAnother != null) {
                        updateStatus("#${acc.index} 2FA Go")
                        tapPoint(screenW * 0.50f, (tryAnother.bounds.top - dp(40)).toFloat())
                        totpClicked = true
                        totpClickedAt = now
                        totpSubmitAttempts++
                        waitingForLoginFinish = true
                        markProgress()
                        setCooldown(2000L)
                        return
                    }
                }
            } else {
                updateStatus("#${acc.index} Loading")
            }
            return
        }

        // ---------------------------------------------------------
        // 4. Instagram Login Form (Username + Password + Log in)
        //    BUTTON 2 FIX: Always use real gesture tapPoint FIRST on "Log in"
        // ---------------------------------------------------------
        if (isLoginForm) {
            igLandingAttempts = 0

            if (waitingForLoginFinish && mode == PrefsStore.MODE_SEMI) {
                PrefsStore.markAccountDone(this, acc.id)
                resetAccountProgress()
                activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
                setCooldown(700L)
                return
            }

            val userField = formInputs.firstOrNull {
                it.labelLower.contains("username") || it.labelLower.contains("email") || it.labelLower.contains("mobile")
            } ?: formInputs.firstOrNull()

            val passField = formInputs.firstOrNull {
                it !== userField && (it.isPassword || it.labelLower.contains("password"))
            } ?: formInputs.getOrNull(1)

            if (userField == null || passField == null) {
                updateStatus("#${acc.index} No Input")
                return
            }

            val userHasValue = isUserPopulated(userField, acc.user)
            if (!userHasValue && userFillAttempts < 3) {
                userFillAttempts++
                updateStatus("#${acc.index} User")
                fillEditFieldRobust(userField, acc.user) {}
                markProgress()
                setCooldown(950L)
                return
            }

            val passHasValue = passFilledOk || isPassPopulated(passField)
            if (!passHasValue && passFillAttempts < 3) {
                passFillAttempts++
                updateStatus("#${acc.index} Pass")
                fillEditFieldRobust(passField, acc.pass) { ok ->
                    if (ok) passFilledOk = true
                }
                markProgress()
                setCooldown(950L)
                return
            }

            if (!loginClicked || (now - loginClickedAt > 4200L && loginSubmitAttempts < 3)) {
                val loginBtn = findSmallestButtonByText(nodes, "log in", minTop = passField.bounds.bottom - dp(8))
                    ?: findSmallestButtonByText(nodes, "log in", minTop = (screenH * 0.25f).toInt())

                if (loginBtn != null) {
                    updateStatus("#${acc.index} Login")
                    // Attempt 0 & 2 -> real finger gesture tap; Attempt 1 -> ACTION_CLICK fallback
                    clickNodeOrTap(loginBtn, preferGesture = (loginSubmitAttempts % 2 == 0))
                    loginClicked = true
                    loginClickedAt = now
                    loginSubmitAttempts++
                    markProgress()
                    setCooldown(2200L)
                    return
                } else if (loginSubmitAttempts == 0) {
                    // Fallback if "Log in" text wasn't exposed: tap centered below Password field
                    updateStatus("#${acc.index} Login")
                    tapPoint(screenW * 0.50f, (passField.bounds.bottom + dp(42)).toFloat())
                    loginClicked = true
                    loginClickedAt = now
                    loginSubmitAttempts++
                    markProgress()
                    setCooldown(2200L)
                    return
                }
            } else {
                updateStatus("#${acc.index} Logging...")
            }
            return
        }

        // ---------------------------------------------------------
        // 5. Instagram Landing ("Open Instagram" / "Log in or Sign up")
        //    BUTTON 1 FIX: Always use real gesture tapPoint FIRST on the blue "Log in" link!
        //    Note: "Log in" (blue) is on the LEFT (~40% screenW), "or" (white) is dead center (50%).
        // ---------------------------------------------------------
        if (isIgLanding) {
            updateStatus("#${acc.index} IG Login")
            val attempt = igLandingAttempts
            igLandingAttempts++

            val exactLogin = nodes.filter {
                it.bounds.top >= (screenH * 0.35f).toInt() &&
                    (it.exactTextLower == "log in" || it.exactDescLower == "log in") &&
                    it.bounds.width() in dp(18)..(screenW * 0.60f).toInt() &&
                    it.bounds.height() > dp(10)
            }.minByOrNull { it.area }

            val comboNode = findSmallestButtonByText(nodes, "log in or sign up", minTop = (screenH * 0.35f).toInt())
                ?: findSmallestContaining(nodes, "log in or sign up", minTop = (screenH * 0.35f).toInt(), maxHeight = dp(110))

            val openIgNode = findSmallestButtonByText(nodes, "open instagram", minTop = (screenH * 0.30f).toInt())
                ?: findSmallestContaining(nodes, "open instagram", minTop = (screenH * 0.30f).toInt(), maxHeight = dp(110))

            when {
                exactLogin != null && attempt % 3 != 2 -> {
                    // Real finger tap directly on the blue "Log in" link node
                    tapPoint(exactLogin.bounds.centerX().toFloat(), exactLogin.bounds.centerY().toFloat())
                }
                exactLogin != null -> {
                    clickNodeOrTap(exactLogin, preferGesture = false)
                }
                comboNode != null && attempt % 3 == 0 -> {
                    // Real finger tap directly on the blue "Log in" word (left side of "Log in or Sign up")
                    val tapX = if (comboNode.bounds.width() > (screenW * 0.60f).toInt()) {
                        screenW * 0.405f
                    } else {
                        comboNode.bounds.left + comboNode.bounds.width() * 0.19f
                    }
                    tapPoint(tapX, comboNode.bounds.centerY().toFloat())
                }
                comboNode != null && attempt % 3 == 1 -> {
                    // Slightly adjusted X in case font size shifts "Log in" slightly right
                    val tapX = if (comboNode.bounds.width() > (screenW * 0.60f).toInt()) {
                        screenW * 0.435f
                    } else {
                        comboNode.bounds.left + comboNode.bounds.width() * 0.25f
                    }
                    tapPoint(tapX, comboNode.bounds.centerY().toFloat())
                }
                openIgNode != null -> {
                    // Tap directly on "Log in" below the blue "Open Instagram" button
                    tapPoint(screenW * 0.405f, (openIgNode.bounds.bottom + dp(40)).toFloat())
                }
                else -> {
                    tapPoint(screenW * 0.405f, screenH * 0.61f)
                }
            }

            markProgress()
            setCooldown(1400L)
            return
        }

        // ---------------------------------------------------------
        // 6. FULL AUTO ONLY — Coinsta Native Screens
        // ---------------------------------------------------------
        if (mode != PrefsStore.MODE_FULL) {
            updateStatus("Semi #${acc.index}")
            return
        }

        if (isWarmingOrConnecting || isPostLoginRedirect) {
            updateStatus("#${acc.index} Wait...")
            markProgress()
            setCooldown(1000L)
            return
        }

        if (isNewAccountDialog) {
            val cont = findSmallestButtonByText(nodes, "continue", minTop = (screenH * 0.30f).toInt())
            if (cont != null) {
                updateStatus("#${acc.index} Confirm")
                clickNodeOrTap(cont, preferGesture = false)
                markProgress()
                setCooldown(1300L)
            }
            return
        }

        if (isSelectLoginMethod) {
            val cont = findSmallestButtonByText(nodes, "continue", minTop = (screenH * 0.65f).toInt())
                ?: findSmallestButtonByText(nodes, "continue", minTop = (screenH * 0.40f).toInt())
            if (cont != null) {
                updateStatus("#${acc.index} Engine")
                clickNodeOrTap(cont, preferGesture = false)
                markProgress()
                setCooldown(1500L)
            }
            return
        }

        if (isAccountManager) {
            updateStatus("#${acc.index} +ADD")
            val addBtn = nodes.filter { n ->
                val t = n.exactTextLower
                val d = n.exactDescLower
                n.bounds.top < (screenH * 0.42f).toInt() &&
                    (t == "add" || t == "+ add" || d == "add" || d == "+ add" ||
                        (t.contains("add") && !t.contains("manager")))
            }.minByOrNull { it.area }

            if (addBtn != null) {
                clickNodeOrTap(addBtn, preferGesture = false)
            } else {
                val mgr = findSmallestContaining(nodes, "account manager", maxHeight = dp(100))
                val tapY = if (mgr != null) (mgr.bounds.bottom + dp(52)).toFloat() else screenH * 0.27f
                tapPoint(screenW * 0.78f, tapY)
            }
            markProgress()
            setCooldown(1300L)
            return
        }

        if (isCoinstaHome) {
            updateStatus("#${acc.index} Switch")
            val followersNode = findSmallestButtonByText(nodes, "followers")
            val plusPill = nodes.filter { n ->
                val t = n.text.trim()
                t.startsWith("+") &&
                    t.length > 2 &&
                    !t.equals("+1", ignoreCase = true) &&
                    n.bounds.top in dp(50)..(screenH * 0.38f).toInt()
            }.minByOrNull { it.area }

            if (plusPill != null) {
                clickNodeOrTap(plusPill, preferGesture = false)
            } else if (followersNode != null) {
                val tapX = followersNode.bounds.centerX().toFloat()
                val tapY = (followersNode.bounds.top - dp(56)).toFloat().coerceAtLeast(dp(105).toFloat())
                tapPoint(tapX, tapY)
            } else {
                tapPoint(screenW * 0.50f, screenH * 0.245f)
            }
            markProgress()
            setCooldown(1400L)
            return
        }

        updateStatus("Wait Screen")

        if (now - lastProgressAt > 45_000L) {
            stopAuto("Auto paused (timeout)")
        }
    }

    // ---------------------------------------------------------
    // Deep Node Collector (WebView & Dialog Safe)
    // ---------------------------------------------------------
    private fun collectForeignNodes(screenW: Int, screenH: Int): List<NodeSnap> {
        val result = ArrayList<NodeSnap>(160)
        val visitedRoots = ArrayList<AccessibilityNodeInfo>()
        val myPkg = packageName

        fun addRootIfForeign(root: AccessibilityNodeInfo?) {
            if (root == null) return
            val pkg = root.packageName?.toString() ?: ""
            if (pkg == myPkg || pkg == "com.android.systemui") return
            if (visitedRoots.any { it == root }) return
            visitedRoots.add(root)
            traverse(root, result, 0, screenW, screenH)
        }

        try { addRootIfForeign(rootInActiveWindow) } catch (_: Exception) {}

        try {
            val winList = windows
            if (winList != null) {
                val sorted = winList.sortedByDescending { it.layer }
                for (w in sorted) {
                    if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                    addRootIfForeign(w.root)
                }
            }
        } catch (_: Exception) {}

        return result
    }

    private fun traverse(
        node: AccessibilityNodeInfo,
        out: MutableList<NodeSnap>,
        depth: Int,
        screenW: Int,
        screenH: Int
    ) {
        if (depth > 85 || out.size > 1500) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        val txt = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString() ?: ""
        } else {
            ""
        }
        val viewId = node.viewIdResourceName ?: ""
        val cls = node.className?.toString() ?: ""
        val supportsSetText = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        val editable = node.isEditable || cls.contains("EditText", ignoreCase = true) || supportsSetText

        val onScreen = bounds.width() > 2 && bounds.height() > 2 &&
            bounds.right > 0 && bounds.bottom > 0 &&
            bounds.left < screenW && bounds.top < screenH

        if (onScreen && (txt.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || editable || node.isClickable)) {
            out.add(
                NodeSnap(
                    node = node,
                    text = txt,
                    desc = desc,
                    hint = hint,
                    viewId = viewId,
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
            traverse(child, out, depth + 1, screenW, screenH)
        }
    }

    private fun findSmallestButtonByText(
        nodes: List<NodeSnap>,
        exactLower: String,
        minTop: Int = 0
    ): NodeSnap? {
        return nodes.filter {
            it.bounds.top >= minTop &&
                (it.exactTextLower == exactLower || it.exactDescLower == exactLower) &&
                it.bounds.width() > dp(16) && it.bounds.height() > dp(10)
        }.minByOrNull { it.area }
    }

    private fun findSmallestContaining(
        nodes: List<NodeSnap>,
        needleLower: String,
        minTop: Int = 0,
        maxHeight: Int = Int.MAX_VALUE
    ): NodeSnap? {
        return nodes.filter {
            it.bounds.top >= minTop &&
                it.bounds.height() <= maxHeight &&
                it.labelLower.contains(needleLower) &&
                it.bounds.width() > dp(16) && it.bounds.height() > dp(10)
        }.minByOrNull { it.area }
    }

    private fun isUserPopulated(snap: NodeSnap, expectedUser: String): Boolean {
        val t = snap.text.trim()
        if (t.isEmpty()) return false
        val low = t.lowercase(Locale.US)
        if (low.contains("username") || low.contains("mobile number") || low.contains("email")) return false
        if (snap.hint.isNotEmpty() && low == snap.hint.trim().lowercase(Locale.US)) return false
        return t.equals(expectedUser, ignoreCase = true) || t.length >= 3
    }

    private fun isPassPopulated(snap: NodeSnap): Boolean {
        val t = snap.text.trim()
        if (t.isEmpty()) return false
        val low = t.lowercase(Locale.US)
        if (low == "password") return false
        if (snap.hint.isNotEmpty() && low == snap.hint.trim().lowercase(Locale.US)) return false
        return true
    }

    private fun fillEditFieldRobust(snap: NodeSnap, value: String, onDone: (Boolean) -> Unit) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ig_auto", value))
        } catch (_: Exception) {}

        snap.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        tapPoint(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat())

        handler.postDelayed({
            try {
                val target = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: run {
                    snap.node.refresh()
                    snap.node
                }

                val existingLen = target.text?.length ?: 0
                if (existingLen > 0) {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                    }
                    target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }

                val setArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                }
                val setOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)

                handler.postDelayed({
                    try {
                        target.refresh()
                        val cur = target.text?.toString()?.trim() ?: ""
                        val looksEmpty = cur.isEmpty() ||
                            cur.equals(snap.hint, ignoreCase = true) ||
                            cur.equals("password", ignoreCase = true) ||
                            cur.equals("code", ignoreCase = true) ||
                            cur.lowercase(Locale.US).contains("username, email")

                        if (!setOk || looksEmpty) {
                            val pasteOk = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                            onDone(setOk || pasteOk)
                        } else {
                            onDone(true)
                        }
                    } catch (_: Exception) {
                        onDone(setOk)
                    }
                }, 220L)
            } catch (_: Exception) {
                onDone(false)
            }
        }, 300L)
    }

    private fun clickNodeOrTap(snap: NodeSnap, preferGesture: Boolean) {
        if (preferGesture) {
            tapPoint(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat())
            return
        }
        var cur: AccessibilityNodeInfo? = snap.node
        var hops = 0
        while (cur != null && hops < 5) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return
            }
            cur = cur.parent
            hops++
        }
        tapPoint(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat())
    }

    private fun tapPoint(x: Float, y: Float) {
        val safeX = x.coerceIn(4f, (resources.displayMetrics.widthPixels - 4).toFloat())
        val safeY = y.coerceIn(4f, (resources.displayMetrics.heightPixels - 4).toFloat())
        val path = Path().apply { moveTo(safeX, safeY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 85L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
