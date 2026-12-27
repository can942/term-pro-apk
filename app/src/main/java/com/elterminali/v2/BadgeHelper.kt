package com.elterminali.v2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

object BadgeHelper {
    const val CHANNEL_BADGE = "et_v2_rks_badge_v70"
    const val CHANNEL_LOCKBAR = "et_v2_lockscreen_ctrl_v70"
    const val CHANNEL_ALARM = "et_v2_rks_alarm_loud"
    private const val NOTIF_ID_BADGE = 7101
    private const val NOTIF_ID_ALARM = 7102
    private const val NOTIF_ID_LOCKBAR = 7103

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // IMPORTANCE_DEFAULT + sessiz: Xiaomi/MIUI, Samsung ve Android 12-15 ikon rozeti + kilit ekranında gizlenmez!
        val badgeCh = NotificationChannel(
            CHANNEL_BADGE,
            "Bugünkü RKS İkon Rozeti",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Uygulama ikonu üzerinde bugünkü RKS sayısını gösterir"
            setShowBadge(true)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(badgeCh)

        val lockCh = NotificationChannel(
            CHANNEL_LOCKBAR,
            "Kilit Ekranı Hızlı Kontrol (Okut & RKS)",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Kilit ekranında MP3 kontrolü gibi hızlı Okut ve RKS çubuğu"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(lockCh)

        val alarmCh = NotificationChannel(
            CHANNEL_ALARM,
            "RKS Kilit Ekranı Alarmları",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Kilit ekranında ve uygulama kapalıyken çalan RKS hatırlatıcıları"
            setShowBadge(true)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(alarmCh)
    }

    private fun applyXiaomiMiuiBadge(notif: Notification, count: Int) {
        try {
            val field = notif.javaClass.getDeclaredField("extraNotification")
            val extra = field.get(notif) ?: return
            val method = extra.javaClass.getDeclaredMethod("setMessageCount", Int::class.javaPrimitiveType)
            method.invoke(extra, count)
        } catch (_: Exception) {}
    }

    fun updateIconRksBadge(ctx: Context, urgentCount: Int, topLine: String = "") {
        ensureChannels(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // 1) Kilit ekranı MP3 tarzı kontrol çubuğunu her zaman tazele
        updateLockScreenControlBar(ctx, urgentCount, topLine)

        // 2) İkon rozeti kapalıysa veya acil ürün yoksa rozeti temizle
        if (!RksDataStore.isBadgeEnabled(ctx) || urgentCount <= 0) {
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
        val bodyTxt = if (topLine.isNotBlank()) topLine else "Listeyi görmek için dokun."
        val notif = NotificationCompat.Builder(ctx, CHANNEL_BADGE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Bugün / Geçmiş RKS: $urgentCount ürün")
            .setContentText(bodyTxt)
            .setNumber(urgentCount)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pi)
            .build()
        applyXiaomiMiuiBadge(notif, urgentCount)
        try {
            nm.notify(NOTIF_ID_BADGE, notif)
        } catch (_: SecurityException) {}
        sendLauncherBadgeBroadcasts(ctx, urgentCount)
    }

    fun updateLockScreenControlBar(ctx: Context, urgentCount: Int, topLine: String = "") {
        ensureChannels(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!RksDataStore.isLockBarEnabled(ctx) || RksDataStore.isWiped(ctx)) {
            nm.cancel(NOTIF_ID_LOCKBAR)
            return
        }

        val scanIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("widget_action", "cam")
        }
        val scanPi = PendingIntent.getActivity(
            ctx, 211, scanIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rksIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("widget_action", "rks")
        }
        val rksPi = PendingIntent.getActivity(
            ctx, 212, rksIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val refreshIntent = Intent(ctx, LockBarActionReceiver::class.java).apply {
            action = LockBarActionReceiver.ACTION_REFRESH
        }
        val refreshPi = PendingIntent.getBroadcast(
            ctx, 213, refreshIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (urgentCount > 0) "El Terminali • Bugün RKS: $urgentCount" else "El Terminali • Acil RKS Yok"
        val sub = if (topLine.isNotBlank()) topLine else "Hızlı Okut veya RKS listesini aç (${RksDataStore.nowTrTimeStr(ctx)})"

        val notif = NotificationCompat.Builder(ctx, CHANNEL_LOCKBAR)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(sub)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(rksPi)
            .addAction(android.R.drawable.ic_menu_camera, "Okut", scanPi)
            .addAction(android.R.drawable.ic_menu_agenda, "RKS ($urgentCount)", rksPi)
            .addAction(android.R.drawable.ic_popup_sync, "Yenile", refreshPi)
            .build()
        try {
            nm.notify(NOTIF_ID_LOCKBAR, notif)
        } catch (_: SecurityException) {}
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
        val effBadge = if (badgeNum > 0) badgeNum else 1
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ALARM)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setNumber(effBadge)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setContentIntent(pi)
            .build()
        applyXiaomiMiuiBadge(notif, effBadge)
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
        try {
            ctx.sendBroadcast(Intent("android.intent.action.BADGE_COUNT_UPDATE").apply {
                putExtra("badge_count", count)
                putExtra("badge_count_package_name", pkg)
                putExtra("badge_count_class_name", cls)
            })
        } catch (_: Exception) {}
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
