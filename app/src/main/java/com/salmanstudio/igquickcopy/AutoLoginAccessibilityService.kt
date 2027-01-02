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
    private var waitingForSuspendedDismiss = false
    private var waitingForErrorModalDismiss = false
    private var waitingForDisabledDismiss = false
    private var cooldownUntil = 0L
    private var lastProgressAt = 0L
    private var gestureBusy = false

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
                handler.postDelayed(this, 600L)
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
            gestureBusy = false
            waitingForSuspendedDismiss = false
            waitingForErrorModalDismiss = false
            waitingForDisabledDismiss = false
            cooldownUntil = 0L
            lastProgressAt = System.currentTimeMillis()
            val mode = PrefsStore.getAutoMode(this)
            val modeTag = if (mode == PrefsStore.MODE_SEMI) "Semi" else "Full"
            updateStatus("$modeTag #${activeAccount!!.index}")
            Toast.makeText(this, "$modeTag Auto Started (#${activeAccount!!.index})", Toast.LENGTH_SHORT).show()
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed(tickRunnable, 300L)
        }
    }

    fun stopAuto(toastMsg: String?) {
        handler.post {
            isAutoRunning = false
            gestureBusy = false
            waitingForSuspendedDismiss = false
            waitingForErrorModalDismiss = false
            waitingForDisabledDismiss = false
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
        val isPostLoginRedirect = hasAny("deola=1", "accounts/onetap")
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

        val isTelegramJoinPopup = hasAny("join our telegram channel", "join channel") &&
            hasAny("later")

        val isAccountSuspendedPopup = hasAny(
            "account suspended",
            "this account has been suspended by instagram"
        ) && hasAny("refresh", "please enter a different account", "suspended by instagram")

        val isIgErrorModal = hasAny(
            "can't find account",
            "we can't find an account",
            "incorrect password",
            "the password you entered is incorrect",
            "password was incorrect"
        ) && hasAny("try again", "sign up", "get code")

        if (!isAccountSuspendedPopup) {
            waitingForSuspendedDismiss = false
        }
        if (!isIgErrorModal) {
            waitingForErrorModalDismiss = false
        }

        val isAccountDisabledPopup = hasAny(
            "account disabled",
            "this account is disabled"
        ) && hasAny("retry", "active it or", "login with another account")

        if (!isAccountDisabledPopup) {
            waitingForDisabledDismiss = false
        }

        val isAltLoginSheet = hasAny(
            "instagram website login: mobile",
            "instagram website login"
        ) && hasAny("log in with instagram", "login with cookies", "mass login")

        val isAltHome = !isAltLoginSheet &&
            hasAny("add account", "+ add account") &&
            hasAny("change account", "mine coins", "engine config", "action settings")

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
        if (waitingForLoginFinish && (isPostLoginRedirect || isWarmingOrConnecting || isCoinstaHome || isAccountManager || isAltHome)) {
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

        // Helper: Only skip the active account if we actually tried to type/login with it.
        // If not, the popup is still lingering from the previous account -> dismiss ONLY, never skip!
        val currentAccWasAttempted = userFillAttempts > 0 || passFilledOk || loginClicked || totpClicked

        // ---------------------------------------------------------
        // 0b. Coinsta "Account Suspended" Popup -> Skip ONLY if attempted, then Click Refresh
        // ---------------------------------------------------------
        if (isAccountSuspendedPopup) {
            if (currentAccWasAttempted && !waitingForSuspendedDismiss) {
                waitingForSuspendedDismiss = true
                sessionSkippedIds.add(acc.id)
                Toast.makeText(this, "Suspended #${acc.index} (${acc.user}) - Refreshing", Toast.LENGTH_SHORT).show()
                resetAccountProgress()
                activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
            }

            val refreshBtn = findSmallestButtonByText(nodes, "refresh", minTop = (screenH * 0.35f).toInt())
                ?: findBestWebButton(nodes, "refresh", minTop = (screenH * 0.35f).toInt(), screenH = screenH)
            if (refreshBtn != null) {
                clickNativeOrTap(refreshBtn, "Refresh")
            } else {
                tapPoint(screenW * 0.50f, screenH * 0.595f, "Refresh")
            }

            markProgress()
            if (activeAccount == null) {
                stopAuto("No more pending accounts")
                return
            }
            updateStatus("Next #${activeAccount!!.index}")
            setCooldown(2200L)
            return
        }

        // ---------------------------------------------------------
        // 0c. Instagram "Can't find account" / "Incorrect Password" Modal
        //     -> Skip ONLY if attempted, then Click "Try again"
        // ---------------------------------------------------------
        if (isIgErrorModal) {
            if (currentAccWasAttempted && !waitingForErrorModalDismiss) {
                waitingForErrorModalDismiss = true
                sessionSkippedIds.add(acc.id)
                Toast.makeText(this, "Skip #${acc.index} (${acc.user}): Invalid ID/Pass", Toast.LENGTH_SHORT).show()
                resetAccountProgress()
                activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
            }

            val tryAgainBtn = findBestWebButton(nodes, "try again", minTop = (screenH * 0.35f).toInt(), screenH = screenH)
                ?: findSmallestButtonByText(nodes, "try again", minTop = (screenH * 0.35f).toInt())
            if (tryAgainBtn != null) {
                tapAndClickWebButton(tryAgainBtn, screenW, "TryAgain")
            } else {
                tapPoint(screenW * 0.50f, screenH * 0.60f, "TryAgain")
            }

            markProgress()
            if (activeAccount == null) {
                stopAuto("No more pending accounts")
                return
            }
            updateStatus("Next #${activeAccount!!.index}")
            setCooldown(1600L)
            return
        }

        // ---------------------------------------------------------
        // 0d. "Account disabled" Popup -> Skip ONLY if attempted, then Click "RETRY"
        // ---------------------------------------------------------
        if (isAccountDisabledPopup) {
            if (currentAccWasAttempted && !waitingForDisabledDismiss) {
                waitingForDisabledDismiss = true
                sessionSkippedIds.add(acc.id)
                Toast.makeText(this, "Disabled #${acc.index} (${acc.user}) - Retrying", Toast.LENGTH_SHORT).show()
                resetAccountProgress()
                activeAccount = PrefsStore.getNextPendingAccount(this, sessionSkippedIds)
            }

            val retryBtn = findSmallestButtonByText(nodes, "retry", minTop = (screenH * 0.35f).toInt())
                ?: findBestWebButton(nodes, "retry", minTop = (screenH * 0.35f).toInt(), screenH = screenH)
            if (retryBtn != null) {
                clickNativeOrTap(retryBtn, "Retry")
            } else {
                tapPoint(screenW * 0.82f, screenH * 0.555f, "Retry")
            }

            markProgress()
            if (activeAccount == null) {
                stopAuto("No more pending accounts")
                return
            }
            updateStatus("Next #${activeAccount!!.index}")
            setCooldown(1800L)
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
                clickNativeOrTap(minBtn, "#${acc.index}")
            } else if (setupDismissAttempts % 2 == 0 && setupNode != null) {
                val tapX = (screenW * 0.76f).coerceAtMost((screenW - dp(32)).toFloat())
                tapPoint(tapX, setupNode.bounds.centerY().toFloat(), "Setup")
            } else {
                tapPoint(screenW * 0.92f, screenH * 0.72f, "Setup")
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
            val notNow = findBestWebButton(nodes, "not now", minTop = (screenH * 0.25f).toInt(), screenH = screenH)
            if (notNow != null) {
                updateStatus("#${acc.index} Not Now")
                tapAndClickWebButton(notNow, screenW, "#${acc.index} NotNow")
                waitingForLoginFinish = true
                markProgress()
                setCooldown(1400L)
                return
            }
        }

        // ---------------------------------------------------------
        // 2c. Dismiss Coinsta "Join Our Telegram Channel" Popup -> "Later"
        // ---------------------------------------------------------
        if (isTelegramJoinPopup) {
            val laterBtn = findSmallestButtonByText(nodes, "later", minTop = (screenH * 0.40f).toInt())
                ?: findBestWebButton(nodes, "later", minTop = (screenH * 0.40f).toInt(), screenH = screenH)
            updateStatus("Later")
            if (laterBtn != null) {
                clickNativeOrTap(laterBtn, "Later")
            } else {
                tapPoint(screenW * 0.30f, screenH * 0.69f, "Later")
            }
            markProgress()
            setCooldown(1100L)
            return
        }

        // ---------------------------------------------------------
        // 3. Instagram 2FA Screen ("Go to your authentication app")
        //    BUTTON 3 — Unstoppable multi-layer submit:
        //    Attempt 0: ACTION_IME_ENTER on Code field + safe WebView ACTION_CLICK on Continue
        //    Attempt 1: Real gesture tap on Continue bounds center
        //    Attempt 2: Real gesture tap on midpoint between "Trust this device" & "Try another way"
        //    Attempt 3: Safe WebView ACTION_CLICK + gesture tap at (50% W, 75% H)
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
                fillEditFieldClean(codeField, code) { ok ->
                    if (ok) totpFilledOk = true
                }
                markProgress()
                setCooldown(900L)
                return
            }

            if (!totpClicked || (now - totpClickedAt > 2400L && totpSubmitAttempts < 5)) {
                val continueBtn = findBestWebButton(nodes, "continue", minTop = codeField.bounds.bottom, screenH = screenH)
                    ?: findBestWebButton(nodes, "continue", minTop = (screenH * 0.25f).toInt(), screenH = screenH)

                val attempt = totpSubmitAttempts
                totpClicked = true
                totpClickedAt = now
                totpSubmitAttempts++
                waitingForLoginFinish = true
                markProgress()

                when (attempt % 4) {
                    0 -> {
                        // Layer 1: Direct gesture tap on Continue button + safe button ACTION_CLICK backup
                        if (continueBtn != null) {
                            updateStatus("#${acc.index} 2FA Tap")
                            tapPoint(screenW * 0.50f, continueBtn.bounds.centerY().toFloat(), "#${acc.index} 2FA")
                        } else {
                            val tryAnother = findSmallestContaining(nodes, "try another way", minTop = codeField.bounds.bottom)
                            val tapY = if (tryAnother != null) (tryAnother.bounds.top - dp(40)).toFloat() else screenH * 0.75f
                            updateStatus("#${acc.index} 2FA Tap")
                            tapPoint(screenW * 0.50f, tapY, "#${acc.index} 2FA")
                        }
                    }
                    1 -> {
                        // Layer 2: ACTION_IME_ENTER on Code field + safe WebView button ACTION_CLICK
                        updateStatus("#${acc.index} 2FA Ent")
                        val entered = submitFieldWithImeEnter(codeField)
                        if (continueBtn != null) {
                            clickWebButtonSafe(continueBtn, screenH)
                        }
                        if (!entered && continueBtn == null) {
                            tapPoint(screenW * 0.50f, screenH * 0.75f, "#${acc.index} 2FA")
                        }
                    }
                    2 -> {
                        // Layer 3: Midpoint between "Trust this device" and "Try another way"
                        val trust = findSmallestContaining(nodes, "trust this device", minTop = codeField.bounds.bottom)
                        val tryAnother = findSmallestContaining(nodes, "try another way", minTop = codeField.bounds.bottom)
                        val tapY = when {
                            trust != null && tryAnother != null -> (trust.bounds.bottom + tryAnother.bounds.top) * 0.5f
                            tryAnother != null -> (tryAnother.bounds.top - dp(40)).toFloat()
                            continueBtn != null -> continueBtn.bounds.centerY().toFloat()
                            else -> screenH * 0.75f
                        }
                        updateStatus("#${acc.index} 2FA Mid")
                        tapPoint(screenW * 0.50f, tapY, "#${acc.index} 2FA")
                    }
                    else -> {
                        // Layer 4: Click every matching Continue node + tap fixed 75% Y
                        updateStatus("#${acc.index} 2FA All")
                        if (continueBtn != null) clickWebButtonSafe(continueBtn, screenH)
                        tapPoint(screenW * 0.50f, screenH * 0.75f, "#${acc.index} 2FA")
                    }
                }
                setCooldown(1900L)
                return
            } else {
                updateStatus("#${acc.index} Loading")
            }
            return
        }

        // ---------------------------------------------------------
        // 4. Instagram Login Form (Username + Password + Log in)
        //    BUTTON 2 — Unstoppable multi-layer submit:
        //    Attempt 0: Real gesture tap on Log in bounds center
        //    Attempt 1: ACTION_IME_ENTER on Password field + safe WebView ACTION_CLICK on Log in
        //    Attempt 2: Real gesture tap on midpoint between Password & "Forgot password?"
        //    Attempt 3: Click safe button + tap (50% W, 57% H)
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
                fillEditFieldClean(userField, acc.user) {}
                markProgress()
                setCooldown(850L)
                return
            }

            val passHasValue = passFilledOk
            if (!passHasValue && passFillAttempts < 3) {
                passFillAttempts++
                updateStatus("#${acc.index} Pass")
                fillEditFieldClean(passField, acc.pass) { ok ->
                    if (ok) passFilledOk = true
                }
                markProgress()
                setCooldown(850L)
                return
            }

            if (!loginClicked || (now - loginClickedAt > 2400L && loginSubmitAttempts < 5)) {
                val loginBtn = findBestWebButton(nodes, "log in", minTop = passField.bounds.bottom - dp(6), screenH = screenH)
                    ?: findBestWebButton(nodes, "log in", minTop = (screenH * 0.25f).toInt(), screenH = screenH)

                val attempt = loginSubmitAttempts
                loginClicked = true
                loginClickedAt = now
                loginSubmitAttempts++
                markProgress()

                when (attempt % 4) {
                    0 -> {
                        val tapY = loginBtn?.bounds?.centerY()?.toFloat()
                            ?: (passField.bounds.bottom + dp(46)).toFloat()
                        updateStatus("#${acc.index} LogTap")
                        tapPoint(screenW * 0.50f, tapY, "#${acc.index} Log")
                    }
                    1 -> {
                        updateStatus("#${acc.index} LogEnt")
                        submitFieldWithImeEnter(passField)
                        if (loginBtn != null) {
                            clickWebButtonSafe(loginBtn, screenH)
                        }
                    }
                    2 -> {
                        val forgot = findSmallestContaining(nodes, "forgot password", minTop = passField.bounds.bottom)
                        val tapY = if (forgot != null) {
                            (passField.bounds.bottom + forgot.bounds.top) * 0.5f
                        } else {
                            (passField.bounds.bottom + dp(46)).toFloat()
                        }
                        updateStatus("#${acc.index} LogMid")
                        tapPoint(screenW * 0.50f, tapY, "#${acc.index} Log")
                    }
                    else -> {
                        updateStatus("#${acc.index} LogAll")
                        if (loginBtn != null) clickWebButtonSafe(loginBtn, screenH)
                        tapPoint(screenW * 0.50f, screenH * 0.57f, "#${acc.index} Log")
                    }
                }
                setCooldown(2000L)
                return
            } else {
                updateStatus("#${acc.index} Logging...")
            }
            return
        }

        // ---------------------------------------------------------
        // 5. Instagram Landing ("Open Instagram" / "Log in or Sign up")
        //    BUTTON 1 — Exact measured X=43% (blue "Log in"), Y=64% (below "Open Instagram")
        // ---------------------------------------------------------
        if (isIgLanding) {
            val attempt = igLandingAttempts
            igLandingAttempts++
            markProgress()

            val exactLogin = nodes.filter {
                it.bounds.top >= (screenH * 0.35f).toInt() &&
                    (it.exactTextLower == "log in" || it.exactDescLower == "log in") &&
                    it.bounds.width() in dp(16)..(screenW * 0.55f).toInt() &&
                    it.bounds.height() in dp(10)..(screenH * 0.12f).toInt()
            }.minByOrNull { it.area }

            val comboNode = findSmallestContaining(nodes, "log in or sign up", minTop = (screenH * 0.35f).toInt(), maxHeight = dp(110))
            val openIgNode = findBestWebButton(nodes, "open instagram", minTop = (screenH * 0.30f).toInt(), screenH = screenH)
                ?: findSmallestContaining(nodes, "open instagram", minTop = (screenH * 0.30f).toInt(), maxHeight = dp(110))

            when (attempt % 4) {
                0 -> {
                    if (exactLogin != null) {
                        updateStatus("#${acc.index} IG Tap")
                        tapPoint(exactLogin.bounds.centerX().toFloat(), exactLogin.bounds.centerY().toFloat(), "#${acc.index} IG")
                    } else if (comboNode != null) {
                        val tapX = if (comboNode.bounds.width() > (screenW * 0.55f).toInt()) {
                            screenW * 0.43f
                        } else {
                            comboNode.bounds.left + comboNode.bounds.width() * 0.20f
                        }
                        updateStatus("#${acc.index} IG Tap")
                        tapPoint(tapX, comboNode.bounds.centerY().toFloat(), "#${acc.index} IG")
                    } else if (openIgNode != null) {
                        updateStatus("#${acc.index} IG Tap")
                        tapPoint(screenW * 0.43f, (openIgNode.bounds.bottom + dp(38)).toFloat(), "#${acc.index} IG")
                    } else {
                        updateStatus("#${acc.index} IG Tap")
                        tapPoint(screenW * 0.43f, screenH * 0.64f, "#${acc.index} IG")
                    }
                }
                1 -> {
                    updateStatus("#${acc.index} IG Clk")
                    val clicked = when {
                        exactLogin != null -> clickWebButtonSafe(exactLogin, screenH)
                        comboNode != null -> clickWebButtonSafe(comboNode, screenH)
                        else -> false
                    }
                    if (!clicked) {
                        val tapY = openIgNode?.let { (it.bounds.bottom + dp(38)).toFloat() } ?: (screenH * 0.64f)
                        tapPoint(screenW * 0.43f, tapY, "#${acc.index} IG")
                    }
                }
                2 -> {
                    updateStatus("#${acc.index} IG Pos")
                    val tapY = when {
                        exactLogin != null -> exactLogin.bounds.centerY().toFloat()
                        openIgNode != null -> (openIgNode.bounds.bottom + dp(38)).toFloat()
                        else -> screenH * 0.64f
                    }
                    tapPoint(screenW * 0.415f, tapY, "#${acc.index} IG")
                }
                else -> {
                    updateStatus("#${acc.index} IG Pos2")
                    tapPoint(screenW * 0.44f, screenH * 0.638f, "#${acc.index} IG")
                }
            }

            setCooldown(1350L)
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

        if (isAltLoginSheet) {
            val mobileLoginBtn = findSmallestButtonByText(nodes, "instagram website login: mobile", minTop = (screenH * 0.35f).toInt())
                ?: findSmallestContaining(nodes, "instagram website login", minTop = (screenH * 0.35f).toInt(), maxHeight = dp(120))
            updateStatus("#${acc.index} Mobile")
            if (mobileLoginBtn != null) {
                clickNativeOrTap(mobileLoginBtn, "#${acc.index} MobileLogin")
            } else {
                tapPoint(screenW * 0.50f, screenH * 0.565f, "#${acc.index} MobileLogin")
            }
            markProgress()
            setCooldown(1600L)
            return
        }

        if (isAltHome) {
            val addAccBtn = findSmallestButtonByText(nodes, "+ add account", minTop = (screenH * 0.08f).toInt())
                ?: findSmallestButtonByText(nodes, "add account", minTop = (screenH * 0.08f).toInt())
                ?: findSmallestContaining(nodes, "add account", minTop = (screenH * 0.08f).toInt(), maxHeight = dp(90))
            updateStatus("#${acc.index} +AddAcc")
            if (addAccBtn != null) {
                clickNativeOrTap(addAccBtn, "#${acc.index} AddAcc")
            } else {
                tapPoint(screenW * 0.37f, screenH * 0.168f, "#${acc.index} AddAcc")
            }
            markProgress()
            setCooldown(1400L)
            return
        }

        if (isNewAccountDialog) {
            val cont = findSmallestButtonByText(nodes, "continue", minTop = (screenH * 0.30f).toInt())
            if (cont != null) {
                updateStatus("#${acc.index} Confirm")
                clickNativeOrTap(cont, "#${acc.index} Cfm")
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
                clickNativeOrTap(cont, "#${acc.index} Eng")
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
                clickNativeOrTap(addBtn, "#${acc.index} ADD")
            } else {
                val mgr = findSmallestContaining(nodes, "account manager", maxHeight = dp(100))
                val tapY = if (mgr != null) (mgr.bounds.bottom + dp(52)).toFloat() else screenH * 0.27f
                tapPoint(screenW * 0.78f, tapY, "#${acc.index} ADD")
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
                clickNativeOrTap(plusPill, "#${acc.index} Sw")
            } else if (followersNode != null) {
                val tapX = followersNode.bounds.centerX().toFloat()
                val tapY = (followersNode.bounds.top - dp(56)).toFloat().coerceAtLeast(dp(105).toFloat())
                tapPoint(tapX, tapY, "#${acc.index} Sw")
            } else {
                tapPoint(screenW * 0.50f, screenH * 0.245f, "#${acc.index} Sw")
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

    // Prefer an actual Button / clickable button-sized node over an inert inner text span
    private fun findBestWebButton(
        nodes: List<NodeSnap>,
        exactLower: String,
        minTop: Int = 0,
        screenH: Int
    ): NodeSnap? {
        val matches = nodes.filter {
            it.bounds.top >= minTop &&
                it.bounds.height() in dp(10)..(screenH * 0.16f).toInt() &&
                (it.exactTextLower == exactLower || it.exactDescLower == exactLower) &&
                it.bounds.width() > dp(16)
        }
        if (matches.isEmpty()) return null
        return matches.firstOrNull { it.className.contains("Button", ignoreCase = true) && it.isClickable }
            ?: matches.firstOrNull { it.isClickable }
            ?: matches.minByOrNull { it.area }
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
        return t.equals(expectedUser, ignoreCase = true)
    }

    private fun isPassPopulated(snap: NodeSnap): Boolean {
        val t = snap.text.trim()
        if (t.isEmpty()) return false
        val low = t.lowercase(Locale.US)
        if (low == "password") return false
        if (snap.hint.isNotEmpty() && low == snap.hint.trim().lowercase(Locale.US)) return false
        return true
    }

    // Clean WebView input filler: uses ACTION_FOCUS + ACTION_SET_TEXT first (NO gesture collision),
    // only falls back to gesture tap + ACTION_PASTE if SET_TEXT didn't populate the field.
    private fun fillEditFieldClean(snap: NodeSnap, value: String, onDone: (Boolean) -> Unit) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ig_auto", value))
        } catch (_: Exception) {}

        try {
            snap.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val existingLen = snap.node.text?.length ?: 0
            if (existingLen > 0) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                }
                snap.node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            }
            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            val setOk = snap.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)

            handler.postDelayed({
                try {
                    snap.node.refresh()
                    val cur = snap.node.text?.toString()?.trim() ?: ""
                    val looksEmpty = cur.isEmpty() ||
                        cur.equals(snap.hint, ignoreCase = true) ||
                        cur.equals("password", ignoreCase = true) ||
                        cur.equals("code", ignoreCase = true) ||
                        cur.lowercase(Locale.US).contains("username, email")

                    if (setOk && !looksEmpty) {
                        onDone(true)
                    } else {
                        // Fallback: real tap + paste
                        tapPoint(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat(), "Fill")
                        handler.postDelayed({
                            try {
                                val target = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: snap.node
                                val pasteOk = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                                onDone(setOk || pasteOk)
                            } catch (_: Exception) {
                                onDone(setOk)
                            }
                        }, 260L)
                    }
                } catch (_: Exception) {
                    onDone(setOk)
                }
            }, 240L)
        } catch (_: Exception) {
            onDone(false)
        }
    }

    // Submits HTML <form> directly from Password or 2FA Code input on Android 11+ (API 30+)
    private fun submitFieldWithImeEnter(field: NodeSnap): Boolean {
        return try {
            field.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val target = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: field.node
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    // Safe WebView button click: clicks button-sized clickable ancestor (NEVER clicks outer WebView!)
    private fun clickWebButtonSafe(snap: NodeSnap, screenH: Int): Boolean {
        val candidates = ArrayList<AccessibilityNodeInfo>()
        var cur: AccessibilityNodeInfo? = snap.node
        var hops = 0
        while (cur != null && hops < 6) {
            val cls = cur.className?.toString() ?: ""
            if (cls.contains("WebView", ignoreCase = true)) break
            val b = Rect()
            cur.getBoundsInScreen(b)
            if (b.height() > (screenH * 0.18f).toInt()) break
            if (cur.isClickable || cur.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                candidates.add(cur)
            }
            cur = cur.parent
            hops++
        }
        // Prefer the outermost button-sized clickable container (<button> / <div role="button"> / <a>)
        for (c in candidates.asReversed()) {
            if (c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        return snap.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun tapAndClickWebButton(snap: NodeSnap, screenW: Int, tag: String) {
        tapPoint(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat(), tag)
        handler.postDelayed({
            try { clickWebButtonSafe(snap, resources.displayMetrics.heightPixels) } catch (_: Exception) {}
        }, 220L)
    }

    private fun clickNativeOrTap(snap: NodeSnap, tag: String) {
        var cur: AccessibilityNodeInfo? = snap.node
        var hops = 0
        while (cur != null && hops < 5) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return
            }
            cur = cur.parent
            hops++
        }
        tapPoint(snap.bounds.centerX().toFloat(), snap.bounds.centerY().toFloat(), tag)
    }

    // MIUI / HyperOS safe finger tap: non-zero path + GestureResultCallback telemetry
    private fun tapPoint(x: Float, y: Float, tag: String) {
        if (gestureBusy) return
        val maxW = (resources.displayMetrics.widthPixels - 4).toFloat()
        val maxH = (resources.displayMetrics.heightPixels - 4).toFloat()
        val safeX = x.coerceIn(4f, maxW)
        val safeY = y.coerceIn(4f, maxH)
        val endX = (safeX + 2f).coerceAtMost(maxW)
        val endY = (safeY + 1f).coerceAtMost(maxH)

        val path = Path().apply {
            moveTo(safeX, safeY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 15L, 95L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        gestureBusy = true
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                gestureBusy = false
                if (isAutoRunning) updateStatus("$tag OK")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                gestureBusy = false
                if (isAutoRunning) updateStatus("$tag Cnc")
            }
        }, handler)

        if (!dispatched) {
            gestureBusy = false
            updateStatus("$tag FAIL")
        }
    }
}
