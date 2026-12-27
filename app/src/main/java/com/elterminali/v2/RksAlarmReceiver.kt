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
        val slotHhmm = intent.getStringExtra("slot_hhmm").orEmpty()

        val todaySummary = RksDataStore.computeLiveSummary(context, daysBefore = 0, onlyReturnable = false)
        val topLine = todaySummary.urgentItems.take(2).joinToString(", ") { it.name }
        BadgeHelper.updateIconRksBadge(context, todaySummary.urgentCount, topLine)
        RksWidgetProvider.refreshAllWidgets(context)

        if (!isMidnight && RksDataStore.isAlarmEnabled(context)) {
            val slotKey = RksDataStore.todayTrDateKey(context) + "_" + slotHhmm.ifBlank { RksDataStore.nowTrTimeStr(context) }
            if (RksDataStore.getLastFiredSlot(context) != slotKey) {
                RksDataStore.setLastFiredSlot(context, slotKey)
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
        }

        AlarmScheduler.rescheduleAll(context)
    }
}
