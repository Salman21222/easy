package com.salmanstudio.igquickcopy

import android.content.Context
import android.content.Intent

object PrefsStore {
    private const val PREF_NAME = "ig_quick_copy_prefs"
    private const val KEY_ACCOUNTS = "accounts_json"

    const val ACTION_DATA_UPDATED = "com.salmanstudio.igquickcopy.DATA_UPDATED"
    const val ACTION_SERVICE_STATE = "com.salmanstudio.igquickcopy.SERVICE_STATE"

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

    fun notifyServiceState(context: Context) {
        val intent = Intent(ACTION_SERVICE_STATE).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }
}
