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

        // 1) Gece 00:01 çevrimdışı Widget + İkon RKS Rozeti otomatik yenileyici
        scheduleMidnightRefresh(ctx)

        // 2) Kullanıcının kurduğu kesin saatli RKS kilit ekranı alarmları
        if (!RksDataStore.isAlarmEnabled(ctx)) return
        val times = RksDataStore.getAlarmTimes(ctx).take(MAX_USER_SLOTS)
        times.forEachIndexed { idx, hhmm ->
            val parts = hhmm.split(":")
            val hh = parts.getOrNull(0)?.toIntOrNull() ?: return@forEachIndexed
            val mm = parts.getOrNull(1)?.toIntOrNull() ?: return@forEachIndexed
            scheduleNextExactAlarm(ctx, REQ_BASE_USER + idx, hh, mm, isMidnight = false)
        }
    }

    fun cancelAll(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        for (i in 0 until MAX_USER_SLOTS) {
            val pi = makePendingIntent(ctx, REQ_BASE_USER + i, isMidnight = false)
            am.cancel(pi)
        }
        am.cancel(makePendingIntent(ctx, REQ_MIDNIGHT, isMidnight = true))
    }

    private fun scheduleMidnightRefresh(ctx: Context) {
        scheduleNextExactAlarm(ctx, REQ_MIDNIGHT, 0, 1, isMidnight = true)
    }

    private fun scheduleNextExactAlarm(ctx: Context, reqCode: Int, hour: Int, minute: Int, isMidnight: Boolean) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val tz = TimeZone.getTimeZone("Europe/Istanbul")
        val cal = Calendar.getInstance(tz).apply {
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 5000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        val pi = makePendingIntent(ctx, reqCode, isMidnight)
        try {
            if (!isMidnight && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                // Çalar saat kesinliği (AlarmClock) — kilit ekranı ve Doze uyku modunda bile tam saatinde çalar!
                val showIntent = PendingIntent.getActivity(
                    ctx, 600,
                    Intent(ctx, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val info = AlarmManager.AlarmClockInfo(cal.timeInMillis, showIntent)
                am.setAlarmClock(info, pi)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
        }
    }

    private fun makePendingIntent(ctx: Context, reqCode: Int, isMidnight: Boolean): PendingIntent {
        val i = Intent(ctx, RksAlarmReceiver::class.java).apply {
            putExtra("is_midnight", isMidnight)
            putExtra("req_code", reqCode)
        }
        return PendingIntent.getBroadcast(
            ctx, reqCode, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
