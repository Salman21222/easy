package com.salmanstudio.igquickcopy

import android.content.Context
import android.content.Intent
import org.json.JSONArray

data class AccountItem(
    val id: String,
    val index: Int,
    val user: String,
    val pass: String,
    val secret: String,
    val done: Boolean
)

object PrefsStore {
    private const val PREF_NAME = "ig_quick_copy_prefs"
    private const val KEY_ACCOUNTS = "accounts_json"
    private const val KEY_AUTO_MODE = "auto_mode"

    const val MODE_FULL = "full"
    const val MODE_SEMI = "semi"

    const val ACTION_DATA_UPDATED = "com.salmanstudio.igquickcopy.DATA_UPDATED"
    const val ACTION_SERVICE_STATE = "com.salmanstudio.igquickcopy.SERVICE_STATE"
    const val ACTION_AUTO_STATE = "com.salmanstudio.igquickcopy.AUTO_STATE"

    fun saveAccounts(context: Context, json: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACCOUNTS, json)
            .apply()
        val intent = Intent(ACTION_DATA_UPDATED).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    fun loadAccounts(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACCOUNTS, "") ?: ""
    }

    fun getNextPendingAccount(context: Context, excludeIds: Set<String> = emptySet()): AccountItem? {
        val raw = loadAccounts(context)
        if (raw.isBlank()) return null
        return try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val done = obj.optBoolean("done", false)
                if (!done && !excludeIds.contains(id)) {
                    val user = obj.optString("user", "").trim()
                    val pass = obj.optString("pass", "").trim()
                    val secret = obj.optString("secret", "").trim()
                    if (user.isNotEmpty() && pass.isNotEmpty()) {
                        return AccountItem(
                            id = id,
                            index = i + 1,
                            user = user,
                            pass = pass,
                            secret = secret,
                            done = false
                        )
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun countPending(context: Context, excludeIds: Set<String> = emptySet()): Int {
        val raw = loadAccounts(context)
        if (raw.isBlank()) return 0
        return try {
            val arr = JSONArray(raw)
            var count = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                if (!obj.optBoolean("done", false) && !excludeIds.contains(id)) {
                    count++
                }
            }
            count
        } catch (_: Exception) {
            0
        }
    }

    fun markAccountDone(context: Context, id: String) {
        val raw = loadAccounts(context)
        if (raw.isBlank()) return
        try {
            val arr = JSONArray(raw)
            var changed = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id", "") == id) {
                    obj.put("done", true)
                    obj.put("cUser", true)
                    obj.put("cPass", true)
                    obj.put("c2fa", true)
                    changed = true
                    break
                }
            }
            if (changed) {
                saveAccounts(context, arr.toString())
            }
        } catch (_: Exception) {}
    }

    fun getAutoMode(context: Context): String {
        val saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_AUTO_MODE, MODE_FULL)
        return if (saved == MODE_SEMI) MODE_SEMI else MODE_FULL
    }

    fun setAutoMode(context: Context, mode: String) {
        val clean = if (mode == MODE_SEMI) MODE_SEMI else MODE_FULL
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_AUTO_MODE, clean)
            .apply()
        notifyAutoState(context)
    }

    fun notifyServiceState(context: Context) {
        val intent = Intent(ACTION_SERVICE_STATE).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    fun notifyAutoState(context: Context) {
        val intent = Intent(ACTION_AUTO_STATE).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }
}
