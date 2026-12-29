package com.elterminali.v2

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews

class RksWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            refreshAllWidgets(context)
        }
    }

    companion object {
        const val ACTION_REFRESH = "com.elterminali.v2.ACTION_WIDGET_REFRESH"

        fun refreshAllWidgets(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, RksWidgetProvider::class.java))
            for (id in ids) {
                updateSingleWidget(context, mgr, id)
            }
            BigFieldWidgetProvider.refreshAll(context)
            MiniScanWidgetProvider.refreshAll(context)
            ShortcutsWidgetProvider.refreshAll(context)
        }

        private fun updateSingleWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_rks)

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("widget_action", "rks")
            }
            val openPi = PendingIntent.getActivity(
                context, 301, openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, openPi)

            val scanIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("widget_action", "cam")
            }
            val scanPi = PendingIntent.getActivity(
                context, 302, scanIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetScan, scanPi)

            val micIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("widget_action", "mic")
            }
            val micPi = PendingIntent.getActivity(
                context, 303, micIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetMic, micPi)

            val summary = RksDataStore.computeLiveSummary(context, daysBefore = 0, onlyReturnable = false)
            if (summary.wiped) {
                views.setTextViewText(R.id.tvWidgetTitle, "El Terminali v2")
                views.setTextViewText(R.id.tvWidgetBadge, "Kapalı")
                views.setInt(R.id.tvWidgetBadge, "setBackgroundResource", R.drawable.badge_red_pill)
                views.setTextViewText(R.id.tvWidgetLine1, "Oturum kapatıldı — tekrar giriş yapın.")
                views.setViewVisibility(R.id.tvWidgetLine2, View.GONE)
                views.setViewVisibility(R.id.tvWidgetLine3, View.GONE)
                views.setViewVisibility(R.id.tvWidgetLine4, View.GONE)
                views.setTextViewText(R.id.tvWidgetFooter, "Veriler güvenlik nedeniyle temizlendi")
                mgr.updateAppWidget(widgetId, views)
                return
            }

            val urgCnt = summary.urgentCount
            views.setTextViewText(R.id.tvWidgetTitle, "El Terminali  |  RKS")
            views.setTextViewText(R.id.tvWidgetBadge, "Bugün: $urgCnt")
            views.setInt(
                R.id.tvWidgetBadge,
                "setBackgroundResource",
                if (urgCnt > 0) R.drawable.badge_red_pill else R.drawable.badge_ok_pill
            )

            val displayItems = (summary.urgentItems + summary.soonItems).take(4)
            val lineIds = intArrayOf(R.id.tvWidgetLine1, R.id.tvWidgetLine2, R.id.tvWidgetLine3, R.id.tvWidgetLine4)
            if (displayItems.isEmpty()) {
                views.setViewVisibility(R.id.tvWidgetLine1, View.VISIBLE)
                views.setTextViewText(R.id.tvWidgetLine1, "Bugün veya 3 gün içinde acil RKS yok.")
                for (i in 1 until lineIds.size) views.setViewVisibility(lineIds[i], View.GONE)
            } else {
                for (i in lineIds.indices) {
                    if (i < displayItems.size) {
                        val it = displayItems[i]
                        val tag = when {
                            it.daysLeft == null -> it.removeDate.ifBlank { it.skt }
                            it.daysLeft < 0 -> "${kotlin.math.abs(it.daysLeft)}g GEÇTİ"
                            it.daysLeft == 0 -> "BUGÜN"
                            it.daysLeft == 1 -> "YARIN"
                            else -> "${it.daysLeft}g kaldı"
                        }
                        views.setViewVisibility(lineIds[i], View.VISIBLE)
                        views.setTextViewText(lineIds[i], "- [$tag] ${it.name}")
                    } else {
                        views.setViewVisibility(lineIds[i], View.GONE)
                    }
                }
            }

            val extraTxt = if (urgCnt > 4) " (+${urgCnt - 4} ürün daha)" else ""
            views.setTextViewText(
                R.id.tvWidgetFooter,
                "Güncel ${RksDataStore.nowTrTimeStr(context)} • 3g yakında: ${summary.soonCount}$extraTxt"
            )
            mgr.updateAppWidget(widgetId, views)
        }
    }
}
