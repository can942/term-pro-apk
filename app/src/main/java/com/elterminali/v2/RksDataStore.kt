package com.elterminali.v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class LocalRksItem(
    val name: String,
    val barcode: String,
    val skt: String,
    val removeDate: String,
    val daysLeft: Int?,
    val returnable: Boolean
)

data class RksSummary(
    val urgentCount: Int,
    val soonCount: Int,
    val urgentItems: List<LocalRksItem>,
    val soonItems: List<LocalRksItem>,
    val wiped: Boolean
)

object RksDataStore {
    private const val PREFS_NAME = "et_v2_native_persistent_store"
    private const val KEY_RKS_SNAPSHOT = "rks_snapshot_json"
    private const val KEY_WIDGET_PAYLOAD = "widget_payload_json"
    private const val KEY_QUICK_SHORTCUTS = "quick_shortcuts_json"
    private const val KEY_ALARM_TIMES = "alarm_times_csv"
    private const val KEY_ALARM_DAYS_BEFORE = "alarm_days_before"
    private const val KEY_ALARM_ENABLED = "alarm_enabled"
    private const val KEY_ALARM_ONLY_RET = "alarm_only_ret"
    private const val KEY_LOCK_BAR_ON = "lock_bar_on"
    private const val KEY_LOCK_BAR_MODE = "lock_bar_mode"
    private const val KEY_BADGE_ENABLED = "badge_icon_enabled"
    private const val KEY_ALERT_MODE = "notif_alert_mode"
    private const val KEY_SERVER_OFFSET_MS = "server_offset_ms"
    private const val KEY_LAST_FIRED_SLOT = "last_fired_alarm_slot"
    private const val KEY_PERMS_PROMPTED = "startup_perms_prompted_v70"
    private const val KEY_WIPED = "session_wiped"
    private const val KEY_INTEGRITY_PREFIX = "integrity_"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveRksSnapshot(ctx: Context, jsonStr: String) {
        prefs(ctx).edit()
            .putString(KEY_RKS_SNAPSHOT, jsonStr)
            .putBoolean(KEY_WIPED, false)
            .apply()
    }

    fun saveWidgetPayload(ctx: Context, jsonStr: String) {
        prefs(ctx).edit()
            .putString(KEY_WIDGET_PAYLOAD, jsonStr)
            .putBoolean(KEY_WIPED, false)
            .apply()
    }

    fun saveQuickShortcutsJson(ctx: Context, jsonStr: String) {
        prefs(ctx).edit().putString(KEY_QUICK_SHORTCUTS, jsonStr).apply()
    }

    fun getQuickShortcutsJson(ctx: Context): String {
        return prefs(ctx).getString(KEY_QUICK_SHORTCUTS, "[]") ?: "[]"
    }

    fun saveAlarmConfig(ctx: Context, timesCsv: String, daysBefore: Int, enabled: Boolean, onlyRet: Boolean) {
        prefs(ctx).edit()
            .putString(KEY_ALARM_TIMES, timesCsv)
            .putInt(KEY_ALARM_DAYS_BEFORE, daysBefore)
            .putBoolean(KEY_ALARM_ENABLED, enabled)
            .putBoolean(KEY_ALARM_ONLY_RET, onlyRet)
            .apply()
    }

    fun getAlarmTimes(ctx: Context): List<String> {
        val raw = prefs(ctx).getString(KEY_ALARM_TIMES, "") ?: ""
        return raw.split(",").map { it.trim() }.filter { Regex("^\\d{1,2}:\\d{2}$").matches(it) }
    }

    fun isAlarmEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ALARM_ENABLED, false)
    fun getAlarmDaysBefore(ctx: Context): Int = prefs(ctx).getInt(KEY_ALARM_DAYS_BEFORE, 0)
    fun isAlarmOnlyReturnable(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ALARM_ONLY_RET, false)

    fun saveLockBar(ctx: Context, enabled: Boolean, mode: String) {
        prefs(ctx).edit()
            .putBoolean(KEY_LOCK_BAR_ON, enabled)
            .putString(KEY_LOCK_BAR_MODE, mode)
            .apply()
    }

    fun isLockBarEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_LOCK_BAR_ON, true)
    fun getLockBarMode(ctx: Context): String = prefs(ctx).getString(KEY_LOCK_BAR_MODE, "urgent") ?: "urgent"

    fun setBadgeEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_BADGE_ENABLED, enabled).apply()
    }

    fun isBadgeEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_BADGE_ENABLED, true)

    fun setAlertMode(ctx: Context, mode: String) {
        val clean = when (mode.lowercase()) {
            "vibrate", "silent" -> mode.lowercase()
            else -> "sound"
        }
        prefs(ctx).edit().putString(KEY_ALERT_MODE, clean).apply()
    }

    fun getAlertMode(ctx: Context): String = prefs(ctx).getString(KEY_ALERT_MODE, "sound") ?: "sound"

    fun saveServerTimeOffset(ctx: Context, offsetMs: Long) {
        // Makul sınırlar içinde (±24 saat) sunucu saat farkını sakla
        val clamped = offsetMs.coerceIn(-86_400_000L, 86_400_000L)
        prefs(ctx).edit().putLong(KEY_SERVER_OFFSET_MS, clamped).apply()
    }

    fun getServerTimeOffset(ctx: Context): Long = prefs(ctx).getLong(KEY_SERVER_OFFSET_MS, 0L)

    fun nowTrustedMs(ctx: Context): Long = System.currentTimeMillis() + getServerTimeOffset(ctx)

    fun getLastFiredSlot(ctx: Context): String = prefs(ctx).getString(KEY_LAST_FIRED_SLOT, "") ?: ""

    fun setLastFiredSlot(ctx: Context, slot: String) {
        prefs(ctx).edit().putString(KEY_LAST_FIRED_SLOT, slot).apply()
    }

    fun isPermsPrompted(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PERMS_PROMPTED, false)
    fun setPermsPrompted(ctx: Context, done: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PERMS_PROMPTED, done).apply()
    }

    fun saveIntegrityHash(ctx: Context, key: String, hash: String) {
        prefs(ctx).edit().putString(KEY_INTEGRITY_PREFIX + key, hash).apply()
    }

    fun getIntegrityHash(ctx: Context, key: String): String {
        return prefs(ctx).getString(KEY_INTEGRITY_PREFIX + key, "") ?: ""
    }

    fun isWiped(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_WIPED, false)

    fun wipeAll(ctx: Context) {
        prefs(ctx).edit().clear().putBoolean(KEY_WIPED, true).commit()
    }

    private fun computeDaysLeftTr(ctx: Context, dateStr: String): Int? {
        val s = dateStr.trim()
        if (!Regex("^\\d{2}\\.\\d{2}\\.\\d{4}$").matches(s)) return null
        return try {
            val parts = s.split(".")
            val tz = TimeZone.getTimeZone("Europe/Istanbul")
            val target = Calendar.getInstance(tz).apply {
                set(Calendar.YEAR, parts[2].toInt())
                set(Calendar.MONTH, parts[1].toInt() - 1)
                set(Calendar.DAY_OF_MONTH, parts[0].toInt())
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val today = Calendar.getInstance(tz).apply {
                timeInMillis = nowTrustedMs(ctx)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val diffMs = target.timeInMillis - today.timeInMillis
            Math.round(diffMs / 86400000.0).toInt()
        } catch (_: Exception) {
            null
        }
    }

    fun computeLiveSummary(ctx: Context, daysBefore: Int = 0, onlyReturnable: Boolean = false): RksSummary {
        if (isWiped(ctx)) {
            return RksSummary(0, 0, emptyList(), emptyList(), wiped = true)
        }
        val raw = prefs(ctx).getString(KEY_RKS_SNAPSHOT, "") ?: ""
        if (raw.isBlank()) {
            return RksSummary(0, 0, emptyList(), emptyList(), wiped = false)
        }
        val urgent = mutableListOf<LocalRksItem>()
        val soon = mutableListOf<LocalRksItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o: JSONObject = arr.optJSONObject(i) ?: continue
                val ret = o.optBoolean("returnable", false)
                if (onlyReturnable && !ret) continue
                val name = o.optString("name", "")
                if (name.isBlank()) continue
                val skt = o.optString("skt", "")
                val rem = o.optString("removeDate", "")
                val targetDate = if (rem.isNotBlank()) rem else skt
                val dLeft = computeDaysLeftTr(ctx, targetDate) ?: (if (o.isNull("daysLeft")) null else o.optInt("daysLeft", 999))
                val item = LocalRksItem(
                    name = name,
                    barcode = o.optString("barcode", ""),
                    skt = skt,
                    removeDate = rem,
                    daysLeft = dLeft,
                    returnable = ret
                )
                if (dLeft != null && dLeft <= daysBefore) {
                    urgent.add(item)
                } else if (dLeft != null && dLeft in (daysBefore + 1)..3) {
                    soon.add(item)
                }
            }
        } catch (_: Exception) {}

        urgent.sortBy { it.daysLeft ?: 999 }
        soon.sortBy { it.daysLeft ?: 999 }
        return RksSummary(urgent.size, soon.size, urgent, soon, wiped = false)
    }

    fun nowTrTimeStr(ctx: Context? = null): String {
        val sdf = SimpleDateFormat("HH:mm", Locale("tr", "TR"))
        sdf.timeZone = TimeZone.getTimeZone("Europe/Istanbul")
        val ms = if (ctx != null) nowTrustedMs(ctx) else System.currentTimeMillis()
        return sdf.format(java.util.Date(ms))
    }

    fun todayTrDateKey(ctx: Context): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("Europe/Istanbul")
        return sdf.format(java.util.Date(nowTrustedMs(ctx)))
    }
}
