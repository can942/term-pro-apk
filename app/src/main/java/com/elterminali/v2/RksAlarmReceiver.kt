package com.elterminali.v2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class RksAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (RksDataStore.isWiped(context)) {
            AlarmScheduler.cancelAll(context)
            BadgeHelper.clearAllNotificationsAndBadge(context)
            RksWidgetProvider.refreshAllWidgets(context)
            return
        }

        val isMidnight = intent.getBooleanExtra("is_midnight", false)

        // 1) Widget ve WhatsApp tarzı ikon RKS rozetini her zaman bugüne göre tazele
        val todaySummary = RksDataStore.computeLiveSummary(context, daysBefore = 0, onlyReturnable = false)
        val topLine = todaySummary.urgentItems.take(2).joinToString(", ") { it.name }
        BadgeHelper.updateIconRksBadge(context, todaySummary.urgentCount, topLine)
        RksWidgetProvider.refreshAllWidgets(context)

        // 2) Eğer kurulu RKS alarm saatiyse ve acil ürün varsa kilit ekranında sesli/titreşimli bildir!
        if (!isMidnight && RksDataStore.isAlarmEnabled(context)) {
            val daysBefore = RksDataStore.getAlarmDaysBefore(context)
            val onlyRet = RksDataStore.isAlarmOnlyReturnable(context)
            val alarmSum = RksDataStore.computeLiveSummary(context, daysBefore, onlyRet)
            if (alarmSum.urgentCount > 0) {
                val preview = alarmSum.urgentItems.take(4).joinToString("\n") { "• ${it.name}" }
                val more = if (alarmSum.urgentCount > 4) "\n+${alarmSum.urgentCount - 4} ürün daha..." else ""
                BadgeHelper.postLoudAlarmNotification(
                    context,
                    "RKS Kaldırma Uyarısı (${alarmSum.urgentCount} ürün)",
                    preview + more,
                    todaySummary.urgentCount
                )
            }
        }

        // 3) Ertesi gün için tüm alarmları otomatik yeniden kur
        AlarmScheduler.rescheduleAll(context)
    }
}
