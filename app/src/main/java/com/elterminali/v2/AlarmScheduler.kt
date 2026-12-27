package com.elterminali.v2

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar
import java.util.TimeZone

object AlarmScheduler {
    private const val REQ_BASE_USER = 5100
    private const val REQ_MIDNIGHT = 5999
    private const val MAX_USER_SLOTS = 12

    fun rescheduleAll(ctx: Context) {
        cancelAll(ctx)
        if (RksDataStore.isWiped(ctx)) return

        scheduleMidnightRefresh(ctx)

        if (!RksDataStore.isAlarmEnabled(ctx)) return
        val times = RksDataStore.getAlarmTimes(ctx).take(MAX_USER_SLOTS)
        times.forEachIndexed { idx, hhmm ->
            val parts = hhmm.split(":")
            val hh = parts.getOrNull(0)?.toIntOrNull() ?: return@forEachIndexed
            val mm = parts.getOrNull(1)?.toIntOrNull() ?: return@forEachIndexed
            scheduleNextExactAlarm(ctx, REQ_BASE_USER + idx, hh, mm, hhmm, isMidnight = false)
        }
    }

    fun cancelAll(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        for (i in 0 until MAX_USER_SLOTS) {
            val pi = makePendingIntent(ctx, REQ_BASE_USER + i, "", isMidnight = false)
            am.cancel(pi)
        }
        am.cancel(makePendingIntent(ctx, REQ_MIDNIGHT, "00:01", isMidnight = true))
    }

    private fun scheduleMidnightRefresh(ctx: Context) {
        scheduleNextExactAlarm(ctx, REQ_MIDNIGHT, 0, 1, "00:01", isMidnight = true)
    }

    private fun scheduleNextExactAlarm(ctx: Context, reqCode: Int, hour: Int, minute: Int, labelHhmm: String, isMidnight: Boolean) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val tz = TimeZone.getTimeZone("Europe/Istanbul")
        val offsetMs = RksDataStore.getServerTimeOffset(ctx)
        val trustedNow = System.currentTimeMillis() + offsetMs

        // Hedef Türkiye duvar saatini hesapla, ardından cihaz saati sapmasını (offsetMs) düşerek
        // gerçek cihaz zamanında tam dakikasında çalmasını sağla (erken çalma önlenir!)
        val cal = Calendar.getInstance(tz).apply {
            timeInMillis = trustedNow
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= trustedNow + 20_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        val triggerDeviceMs = (cal.timeInMillis - offsetMs).coerceAtLeast(System.currentTimeMillis() + 20_000L)
        val pi = makePendingIntent(ctx, reqCode, labelHhmm, isMidnight)
        try {
            if (!isMidnight && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val showIntent = PendingIntent.getActivity(
                    ctx, 600,
                    Intent(ctx, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val info = AlarmManager.AlarmClockInfo(triggerDeviceMs, showIntent)
                am.setAlarmClock(info, pi)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerDeviceMs, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerDeviceMs, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerDeviceMs, pi)
        }
    }

    private fun makePendingIntent(ctx: Context, reqCode: Int, hhmm: String, isMidnight: Boolean): PendingIntent {
        val i = Intent(ctx, RksAlarmReceiver::class.java).apply {
            putExtra("is_midnight", isMidnight)
            putExtra("req_code", reqCode)
            putExtra("slot_hhmm", hhmm)
        }
        return PendingIntent.getBroadcast(
            ctx, reqCode, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
