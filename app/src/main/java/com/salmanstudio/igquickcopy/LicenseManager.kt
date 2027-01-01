package com.salmanstudio.igquickcopy

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

object LicenseManager {

    private const val LICENSE_SERVER_URL = "https://license-bot-u371.onrender.com/verify"

    private const val GITHUB_OWNER = "Salman21222"
    private const val GITHUB_REPO = "easy"
    private const val GITHUB_BRANCH = "main"
    private const val ALLOWED_FILE = "allowed.json"

    private const val ID_SALT = "SALMAN_IGQC_LOCK_V1"
    private const val PREF_NAME = "igqc_license_prefs"
    private const val KEY_SAVED_LICENSE = "saved_license_key"

    // 11 Permanently Whitelisted Devices (No License Key Required)
    private val WHITELISTED_DEVICES = setOf(
        "2B05A36DA5F6", // My Phone
        "284A11118957", // Shorif
        "38D78CF339F5", // New Phone
        "0000A99CDC4F", // emon vai
        "186A680C2F2C", // shorif 2
        "59F2A99CDC4F", // emon vai
        "DB03B7A93BCC", // Phone 7
        "DF8034F4FD40", // Phone 8
        "EAE29B8F1FDB", // Phone 9
        "D5BF7DDA8D47", // Phone 10
        "D27862A8321B"  // Phone 11
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var isCurrentlyApproved: Boolean = false
        private set

    @Volatile
    var lastCheckTimeMs: Long = 0L
        private set

    data class VerifyResult(
        val allowed: Boolean,
        val status: String,
        val message: String,
        val deviceId: String,
        val licenseKey: String = ""
    ) {
        fun toJsonString(): String {
            return JSONObject().apply {
                put("allowed", allowed)
                put("status", status)
                put("message", message)
                put("deviceId", deviceId)
                put("licenseKey", licenseKey)
            }.toString()
        }
    }

    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?: "UNKNOWN_DEVICE"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$ID_SALT:$raw".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02X".format(it) }.take(12)
        return "${hex.substring(0, 4)}-${hex.substring(4, 8)}-${hex.substring(8, 12)}"
    }

    fun getSavedKey(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SAVED_LICENSE, "")?.trim()?.uppercase(Locale.US) ?: ""
    }

    fun saveKey(context: Context, key: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_LICENSE, key.trim().uppercase(Locale.US))
            .apply()
    }

    private fun normalizeId(id: String): String {
        return id.uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
    }

    fun verifyAsync(context: Context, callback: (VerifyResult) -> Unit) {
        val appContext = context.applicationContext
        executor.execute {
            val result = verifySync(appContext, null)
            isCurrentlyApproved = result.allowed
            lastCheckTimeMs = System.currentTimeMillis()
            if (!result.allowed) {
                AutoLoginAccessibilityService.stopAutoExternal(appContext, "Access locked")
            }
            mainHandler.post { callback(result) }
        }
    }

    fun activateKeyAsync(context: Context, rawKey: String, callback: (VerifyResult) -> Unit) {
        val appContext = context.applicationContext
        val cleanKey = rawKey.trim().uppercase(Locale.US)
        executor.execute {
            val result = verifySync(appContext, cleanKey)
            if (result.allowed && cleanKey.isNotEmpty()) {
                saveKey(appContext, cleanKey)
            }
            isCurrentlyApproved = result.allowed
            lastCheckTimeMs = System.currentTimeMillis()
            if (!result.allowed) {
                AutoLoginAccessibilityService.stopAutoExternal(appContext, "Access locked")
            }
            mainHandler.post { callback(result) }
        }
    }

    fun verifySync(context: Context, explicitKey: String?): VerifyResult {
        val deviceId = getDeviceId(context)
        val normMyId = normalizeId(deviceId)
        val keyToUse = (explicitKey ?: getSavedKey(context)).trim().uppercase(Locale.US)

        // 1. Instant approval for the 11 whitelisted devices (no license key needed)
        if (WHITELISTED_DEVICES.contains(normMyId)) {
            return VerifyResult(true, "APPROVED", "Whitelisted Device", deviceId, keyToUse)
        }

        // 2. If user is NOT explicitly submitting a key, check GitHub allowed.json first
        if (explicitKey == null) {
            val ghResult = checkGitHubAllowed(deviceId, normMyId, keyToUse)
            if (ghResult != null && ghResult.allowed) {
                return ghResult
            }
        }

        // 3. If no License Key saved/entered yet, prompt for License Key
        if (keyToUse.isEmpty()) {
            return VerifyResult(
                allowed = false,
                status = "LOCKED",
                message = "Enter your License Key to unlock IG Quick Copy (1 Key = 1 Device).",
                deviceId = deviceId,
                licenseKey = ""
            )
        }

        // 4. Verify License Key against Render License Server (1 Key = 1 Device Lock)
        return verifyWithRenderServer(keyToUse, deviceId)
    }

    private fun verifyWithRenderServer(key: String, deviceId: String): VerifyResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(LICENSE_SERVER_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 35000
                readTimeout = 35000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "IGQuickCopy-Android/2.0")
            }

            val payload = JSONObject().apply {
                put("key", key)
                put("device_id", deviceId)
            }.toString()

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload)
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }

            if (body.isNotBlank()) {
                val json = JSONObject(body)
                val allowed = json.optBoolean("allowed", false)
                val status = json.optString("status", if (allowed) "APPROVED" else "INVALID_KEY")
                val msg = json.optString("message", if (allowed) "License Verified" else "Invalid License Key.")
                VerifyResult(allowed, status, msg, deviceId, key)
            } else {
                VerifyResult(
                    allowed = false,
                    status = "NETWORK_ERROR",
                    message = "License server waking up. Tap Activate Key / Verify Again in a few seconds.",
                    deviceId = deviceId,
                    licenseKey = key
                )
            }
        } catch (_: Exception) {
            VerifyResult(
                allowed = false,
                status = "NETWORK_ERROR",
                message = "Could not reach license server. Check internet and tap Verify Again.",
                deviceId = deviceId,
                licenseKey = key
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun checkGitHubAllowed(deviceId: String, normMyId: String, savedKey: String): VerifyResult? {
        val fetched = fetchAllowedJson() ?: return null
        val (body, serverTimeMs) = fetched
        return try {
            val root = JSONObject(body)
            val lockEnabled = root.optBoolean("enabled", true)
            if (!lockEnabled) {
                return VerifyResult(true, "OPEN", "Unlocked by admin", deviceId, savedKey)
            }
            val allowedAny = root.opt("allowed")
            if (allowedAny is JSONArray) {
                for (i in 0 until allowedAny.length()) {
                    if (normalizeId(allowedAny.optString(i, "")) == normMyId) {
                        return VerifyResult(true, "APPROVED", "Approved", deviceId, savedKey)
                    }
                }
            } else if (allowedAny is JSONObject) {
                val keys = allowedAny.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (normalizeId(k) == normMyId) {
                        val entry = allowedAny.opt(k)
                        val expiry = when (entry) {
                            is JSONObject -> entry.optString("expiry", "forever").trim()
                            is String -> entry.trim()
                            else -> "forever"
                        }
                        if (isExpired(expiry, serverTimeMs)) {
                            return VerifyResult(false, "EXPIRED", "Your access expired on $expiry.", deviceId, savedKey)
                        }
                        return VerifyResult(true, "APPROVED", "Approved", deviceId, savedKey)
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun isExpired(expiry: String, nowMs: Long): Boolean {
        val clean = expiry.trim().lowercase(Locale.US)
        if (clean.isEmpty() || clean == "forever" || clean == "unlimited" || clean == "null") {
            return false
        }
        return try {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsed = sdf.parse(clean) ?: return false
            val endOfDayMs = parsed.time + (24L * 60L * 60L * 1000L) - 1L
            nowMs > endOfDayMs
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchAllowedJson(): Pair<String, Long>? {
        val ts = System.currentTimeMillis()
        val apiUrl = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/contents/$ALLOWED_FILE?ref=$GITHUB_BRANCH&t=$ts"
        fetchUrl(apiUrl, isGitHubApi = true)?.let { return it }
        val rawUrl = "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/$GITHUB_BRANCH/$ALLOWED_FILE?t=$ts"
        return fetchUrl(rawUrl, isGitHubApi = false)
    }

    private fun fetchUrl(urlStr: String, isGitHubApi: Boolean): Pair<String, Long>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache, no-store")
                setRequestProperty("Pragma", "no-cache")
                setRequestProperty("User-Agent", "IGQuickCopy-Android")
                if (isGitHubApi) {
                    setRequestProperty("Accept", "application/vnd.github.v3.raw")
                }
            }
            if (conn.responseCode in 200..299) {
                val serverDate = conn.date.takeIf { it > 0L } ?: System.currentTimeMillis()
                val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                Pair(text, serverDate)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
