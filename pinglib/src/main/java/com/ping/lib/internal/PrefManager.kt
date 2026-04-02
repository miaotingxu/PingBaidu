package com.ping.lib.internal

import android.content.Context
import android.content.SharedPreferences

internal object PrefManager {
    private const val PREF_NAME = "ping_lib_prefs"
    private const val KEY_SERVICE_ENABLED = "service_enabled"

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    fun setServiceEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_SERVICE_ENABLED, enabled).apply()
    }

    fun isServiceEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_SERVICE_ENABLED, false)
    }
}
