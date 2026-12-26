package com.elterminali.v2

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

object BadgeHelper {
    const val CHANNEL_BADGE = "et_v2_rks_badge_silent"
    const val CHANNEL_ALARM = "et_v2_rks_alarm_loud"
    private const val NOTIF_ID_BADGE = 7101
    private const val NOTIF_ID_ALARM = 7102

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val badgeCh = NotificationChannel(
            CHANNEL_BADGE,
            "Bugünkü RKS İkon Rozeti",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Uygulama ikonu üzerinde bugünkü RKS sayısını gösterir"
            setShowBadge(true)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(badgeCh)

        val alarmCh = NotificationChannel(
            CHANNEL_ALARM,
            "RKS Kilit Ekranı Alarmları",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Kilit ekranında ve uygulama kapalıyken çalan RKS hatırlatıcıları"
            setShowBadge(true)
            enableVibration(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(alarmCh)
    }

    fun updateIconRksBadge(ctx: Context, urgentCount: Int, topLine: String = "") {
        ensureChannels(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (urgentCount <= 0) {
            nm.cancel(NOTIF_ID_BADGE)
            sendLauncherBadgeBroadcasts(ctx, 0)
            return
        }
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("widget_action", "rks")
        }
        val pi = PendingIntent.getActivity(
            ctx, 201, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val lockBarOn = RksDataStore.isLockBarEnabled(ctx)
        val bodyTxt = if (topLine.isNotBlank()) topLine else "Listeyi görmek için dokun."
        val notif = NotificationCompat.Builder(ctx, CHANNEL_BADGE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Bugün / Geçmiş RKS: $urgentCount ürün")
            .setContentText(bodyTxt)
            .setNumber(urgentCount)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
            .setSilent(true)
            .setOngoing(lockBarOn)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pi)
            .build()
        try {
            nm.notify(NOTIF_ID_BADGE, notif)
        } catch (_: SecurityException) {}
        sendLauncherBadgeBroadcasts(ctx, urgentCount)
    }

    fun postLoudAlarmNotification(ctx: Context, title: String, body: String, badgeNum: Int) {
        ensureChannels(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("widget_action", "rks")
        }
        val pi = PendingIntent.getActivity(
            ctx, 202, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ALARM)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setNumber(if (badgeNum > 0) badgeNum else 1)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setContentIntent(pi)
            .build()
        try {
            nm.notify(NOTIF_ID_ALARM, notif)
        } catch (_: SecurityException) {}
    }

    fun clearAllNotificationsAndBadge(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancelAll()
        sendLauncherBadgeBroadcasts(ctx, 0)
    }

    private fun sendLauncherBadgeBroadcasts(ctx: Context, count: Int) {
        val pkg = ctx.packageName
        val cls = MainActivity::class.java.name
        // Samsung / TouchWiz / OneUI legacy fallback
        try {
            ctx.sendBroadcast(Intent("android.intent.action.BADGE_COUNT_UPDATE").apply {
                putExtra("badge_count", count)
                putExtra("badge_count_package_name", pkg)
                putExtra("badge_count_class_name", cls)
            })
        } catch (_: Exception) {}
        // Huawei / Honor fallback
        try {
            val bundle = android.os.Bundle().apply {
                putString("package", pkg)
                putString("class", cls)
                putInt("badgenumber", count)
            }
            ctx.contentResolver.call(
                android.net.Uri.parse("content://com.huawei.android.launcher.settings/badge/"),
                "change_badge", null, bundle
            )
        } catch (_: Exception) {}
    }
}
