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
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

object LicenseManager {

    // Configure your GitHub repo here (public repo containing allowed.json)
    private const val GITHUB_OWNER = "Salman21222"
    private const val GITHUB_REPO = "easy"
    private const val GITHUB_BRANCH = "main"
    private const val ALLOWED_FILE = "allowed.json"

    private const val ID_SALT = "SALMAN_IGQC_LOCK_V1"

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
        val deviceId: String
    ) {
        fun toJsonString(): String {
            return JSONObject().apply {
                put("allowed", allowed)
                put("status", status)
                put("message", message)
                put("deviceId", deviceId)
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

    private fun normalizeId(id: String): String {
        return id.uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
    }

    fun verifyAsync(context: Context, callback: (VerifyResult) -> Unit) {
        val appContext = context.applicationContext
        executor.execute {
            val result = verifySync(appContext)
            isCurrentlyApproved = result.allowed
            lastCheckTimeMs = System.currentTimeMillis()
            mainHandler.post { callback(result) }
        }
    }

    fun verifySync(context: Context): VerifyResult {
        val deviceId = getDeviceId(context)
        val normMyId = normalizeId(deviceId)

        val fetched = fetchAllowedJson()
            ?: return VerifyResult(
                allowed = false,
                status = "NETWORK_ERROR",
                message = "Internet connection required to verify access. Turn on data/Wi-Fi and tap Verify Again.",
                deviceId = deviceId
            )

        val (body, serverTimeMs) = fetched
        return try {
            val root = JSONObject(body)
            val lockEnabled = root.optBoolean("enabled", true)
            if (!lockEnabled) {
                return VerifyResult(true, "OPEN", "Unlocked by admin", deviceId)
            }

            val defaultLockMsg = root.optString(
                "message",
                "Access locked. Copy your Device ID and send it to Admin for approval."
            )

            // Support "allowed" as JSONObject (recommended) or JSONArray (simple ID list)
            val allowedAny = root.opt("allowed")
            if (allowedAny is JSONArray) {
                for (i in 0 until allowedAny.length()) {
                    val item = allowedAny.optString(i, "")
                    if (normalizeId(item) == normMyId) {
                        return VerifyResult(true, "APPROVED", "Approved", deviceId)
                    }
                }
                return VerifyResult(false, "LOCKED", defaultLockMsg, deviceId)
            }

            if (allowedAny is JSONObject) {
                val keys = allowedAny.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (normalizeId(key) == normMyId) {
                        val entry = allowedAny.opt(key)
                        val expiry = when (entry) {
                            is JSONObject -> entry.optString("expiry", "forever").trim()
                            is String -> entry.trim()
                            else -> "forever"
                        }

                        if (isExpired(expiry, serverTimeMs)) {
                            return VerifyResult(
                                allowed = false,
                                status = "EXPIRED",
                                message = "Your access expired on $expiry. Contact Admin to renew.",
                                deviceId = deviceId
                            )
                        }
                        return VerifyResult(true, "APPROVED", "Approved", deviceId)
                    }
                }
            }

            VerifyResult(false, "LOCKED", defaultLockMsg, deviceId)
        } catch (_: Exception) {
            VerifyResult(
                allowed = false,
                status = "NETWORK_ERROR",
                message = "Could not read approval list from GitHub. Check allowed.json format and retry.",
                deviceId = deviceId
            )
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
            // Valid until the very end of the expiry date (23:59:59.999 UTC)
            val endOfDayMs = parsed.time + (24L * 60L * 60L * 1000L) - 1L
            nowMs > endOfDayMs
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchAllowedJson(): Pair<String, Long>? {
        val ts = System.currentTimeMillis()
        // 1. GitHub Contents API with raw accept header (instant update, zero CDN delay)
        val apiUrl = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/contents/$ALLOWED_FILE?ref=$GITHUB_BRANCH&t=$ts"
        fetchUrl(apiUrl, isGitHubApi = true)?.let { return it }

        // 2. Fallback to raw.githubusercontent.com if API is rate-limited
        val rawUrl = "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/$GITHUB_BRANCH/$ALLOWED_FILE?t=$ts"
        return fetchUrl(rawUrl, isGitHubApi = false)
    }

    private fun fetchUrl(urlStr: String, isGitHubApi: Boolean): Pair<String, Long>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache, no-store")
                setRequestProperty("Pragma", "no-cache")
                setRequestProperty("User-Agent", "IGQuickCopy-Android")
                if (isGitHubApi) {
                    setRequestProperty("Accept", "application/vnd.github.v3.raw")
                }
            }
            val code = conn.responseCode
            if (code in 200..299) {
                val serverDate = conn.date.takeIf { it > 0L } ?: System.currentTimeMillis()
                val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                Pair(text, serverDate)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
