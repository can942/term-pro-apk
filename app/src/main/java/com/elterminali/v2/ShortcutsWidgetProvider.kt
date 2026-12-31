package com.elterminali.v2

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray

class ShortcutsWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) updateSingle(context, appWidgetManager, id)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        updateSingle(context, appWidgetManager, appWidgetId)
    }

    companion object {
        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, ShortcutsWidgetProvider::class.java))
            for (id in ids) updateSingle(context, mgr, id)
        }

        private fun updateSingle(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_shortcuts)

            val openAppPi = PendingIntent.getActivity(
                context, 329,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.tvWsHeader, openAppPi)
            views.setOnClickPendingIntent(R.id.tvWsEmpty, openAppPi)

            val scanPi = PendingIntent.getActivity(
                context, 330,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("widget_action", "cam")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWsScan, scanPi)

            val micPi = PendingIntent.getActivity(
                context, 350,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("widget_action", "mic")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWsMic, micPi)

            val rowIds = intArrayOf(
                R.id.wsRow0, R.id.wsRow1, R.id.wsRow2, R.id.wsRow3, R.id.wsRow4
            )
            val slotIds = intArrayOf(
                R.id.btnWsSlot0, R.id.btnWsSlot1,
                R.id.btnWsSlot2, R.id.btnWsSlot3,
                R.id.btnWsSlot4, R.id.btnWsSlot5,
                R.id.btnWsSlot6, R.id.btnWsSlot7,
                R.id.btnWsSlot8, R.id.btnWsSlot9
            )

            val arr = try { JSONArray(RksDataStore.getQuickShortcutsJson(context)) } catch (_: Exception) { JSONArray() }
            val count = minOf(arr.length(), slotIds.size)
            views.setTextViewText(R.id.tvWsHeader, "Hızlı Başlat ($count/10)")

            if (count == 0) {
                views.setViewVisibility(R.id.tvWsEmpty, View.VISIBLE)
                for (rId in rowIds) views.setViewVisibility(rId, View.GONE)
            } else {
                views.setViewVisibility(R.id.tvWsEmpty, View.GONE)
                for (r in rowIds.indices) {
                    val leftIdx = r * 2
                    val rightIdx = leftIdx + 1
                    val hasLeft = leftIdx < count
                    val hasRight = rightIdx < count
                    if (!hasLeft && !hasRight) {
                        views.setViewVisibility(rowIds[r], View.GONE)
                        continue
                    }
                    views.setViewVisibility(rowIds[r], View.VISIBLE)

                    for (idx in intArrayOf(leftIdx, rightIdx)) {
                        val obj = if (idx < count) arr.optJSONObject(idx) else null
                        if (obj != null) {
                            val rawName = obj.optString("name", "").ifBlank { obj.optString("group", "Kısayol") }
                            val shortLbl = if (rawName.length > 18) rawName.substring(0, 17) + "…" else rawName
                            views.setViewVisibility(slotIds[idx], View.VISIBLE)
                            views.setTextViewText(slotIds[idx], shortLbl)
                            val actIntent = Intent(context, MainActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                putExtra("widget_action", "qs:$idx")
                            }
                            val pi = PendingIntent.getActivity(
                                context, 331 + idx, actIntent,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                            views.setOnClickPendingIntent(slotIds[idx], pi)
                        } else {
                            views.setViewVisibility(slotIds[idx], View.GONE)
                        }
                    }
                }
            }
            mgr.updateAppWidget(widgetId, views)
        }
    }
}
