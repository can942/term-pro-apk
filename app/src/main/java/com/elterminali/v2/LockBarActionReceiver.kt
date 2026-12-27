package com.elterminali.v2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class LockBarActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_REFRESH) {
            val sum = RksDataStore.computeLiveSummary(context, daysBefore = 0, onlyReturnable = false)
            val top = sum.urgentItems.take(2).joinToString(", ") { it.name }
            BadgeHelper.updateIconRksBadge(context, sum.urgentCount, top)
            RksWidgetProvider.refreshAllWidgets(context)
        }
    }

    companion object {
        const val ACTION_REFRESH = "com.elterminali.v2.ACTION_LOCKBAR_REFRESH"
    }
}
