package com.elterminali.v2

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class BigFieldWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) updateSingle(context, appWidgetManager, id)
    }

    companion object {
        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, BigFieldWidgetProvider::class.java))
            for (id in ids) updateSingle(context, mgr, id)
        }

        private fun updateSingle(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_big_field)

            val scanPi = PendingIntent.getActivity(
                context, 311,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("widget_action", "cam")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val rksPi = PendingIntent.getActivity(
                context, 312,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("widget_action", "rks")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val micPi = PendingIntent.getActivity(
                context, 313,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("widget_action", "mic")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.bigWidgetRoot, rksPi)
            views.setOnClickPendingIntent(R.id.btnBigScan, scanPi)
            views.setOnClickPendingIntent(R.id.btnBigMic, micPi)
            views.setOnClickPendingIntent(R.id.btnBigRks, rksPi)

            val sum = RksDataStore.computeLiveSummary(context, daysBefore = 0, onlyReturnable = false)
            if (sum.wiped) {
                views.setTextViewText(R.id.tvBigBadge, "Kapalı")
                views.setInt(R.id.tvBigBadge, "setBackgroundResource", R.drawable.badge_red_pill)
                views.setTextViewText(R.id.tvBigSummary, "Oturum kapalı — giriş yapın")
            } else {
                views.setTextViewText(R.id.tvBigBadge, "Bugün: ${sum.urgentCount}")
                views.setInt(
                    R.id.tvBigBadge,
                    "setBackgroundResource",
                    if (sum.urgentCount > 0) R.drawable.badge_red_pill else R.drawable.badge_ok_pill
                )
                val txt = if (sum.urgentItems.isNotEmpty()) {
                    sum.urgentItems.take(2).joinToString("\n") { "- ${it.name}" }
                } else if (sum.soonCount > 0) {
                    "Bugün acil yok • 3 gün içinde ${sum.soonCount} ürün var"
                } else {
                    "Bugün veya 3 gün içinde acil RKS yok"
                }
                views.setTextViewText(R.id.tvBigSummary, txt)
            }
            mgr.updateAppWidget(widgetId, views)
        }
    }
}
