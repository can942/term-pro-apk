package com.elterminali.v2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (RksDataStore.isWiped(context)) return
        AlarmScheduler.rescheduleAll(context)
        val summary = RksDataStore.computeLiveSummary(context, daysBefore = 0, onlyReturnable = false)
        val top = summary.urgentItems.take(2).joinToString(", ") { it.name }
        BadgeHelper.updateIconRksBadge(context, summary.urgentCount, top)
        RksWidgetProvider.refreshAllWidgets(context)
    }
}
