package com.bgs.updater

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class UpdatePreferences(context: Context) {

    private val prefs = context.getSharedPreferences("bgs_updater_prefs", Context.MODE_PRIVATE)

    var autoCheckEnabled: Boolean
        get() = prefs.getBoolean("auto_check_enabled", true)
        set(value) = prefs.edit().putBoolean("auto_check_enabled", value).apply()

    var lastCheckedAtMs: Long
        get() = prefs.getLong("last_checked_at_ms", 0L)
        set(value) = prefs.edit().putLong("last_checked_at_ms", value).apply()

    var latestKnownVersion: String
        get() = prefs.getString("latest_known_version", "") ?: ""
        set(value) = prefs.edit().putString("latest_known_version", value).apply()

    fun getLastCheckedFormatted(): String {
        val ts = lastCheckedAtMs
        if (ts <= 0L) return "Never"
        val fmt = SimpleDateFormat("MMM dd, yyyy • hh:mm a", Locale.getDefault())
        return fmt.format(Date(ts))
    }

    fun addHistoryEntry(version: String, status: String) {
        val arr = JSONArray(prefs.getString("update_history", "[]") ?: "[]")
        val entry = JSONObject().apply {
            put("version", version)
            put("status", status)
            put("timestamp", System.currentTimeMillis())
        }
        val updated = JSONArray().apply { put(entry) }
        for (i in 0 until minOf(arr.length(), 14)) {
            updated.put(arr.getJSONObject(i))
        }
        prefs.edit().putString("update_history", updated.toString()).apply()
    }

    fun getHistoryFormatted(): List<String> {
        val arr = JSONArray(prefs.getString("update_history", "[]") ?: "[]")
        val fmt = SimpleDateFormat("MMM dd, hh:mm a", Locale.getDefault())
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ver = o.optString("version")
            val st = o.optString("status")
            val ts = o.optLong("timestamp")
            list.add("v$ver — $st (${fmt.format(Date(ts))})")
        }
        return list
    }
}
