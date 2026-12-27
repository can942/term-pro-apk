package com.elterminali.v2

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray

class ShortcutsWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) updateSingle(context, appWidgetManager, id)
    }

    companion object {
        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, ShortcutsWidgetProvider::class.java))
            for (id in ids) updateSingle(context, mgr, id)
        }

        private fun updateSingle(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_shortcuts)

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
                context, 339,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("widget_action", "mic")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWsMic, micPi)

            val slotIds = intArrayOf(
                R.id.btnWsSlot0, R.id.btnWsSlot1, R.id.btnWsSlot2, R.id.btnWsSlot3, R.id.btnWsSlot4
            )
            val arr = try { JSONArray(RksDataStore.getQuickShortcutsJson(context)) } catch (_: Exception) { JSONArray() }

            for (i in slotIds.indices) {
                val obj = if (i < arr.length()) arr.optJSONObject(i) else null
                if (obj != null) {
                    val label = obj.optString("name", "").ifBlank { obj.optString("group", "Kısayol") }
                    val shortLbl = if (label.length > 14) label.substring(0, 13) + "…" else label
                    views.setViewVisibility(slotIds[i], View.VISIBLE)
                    views.setTextViewText(slotIds[i], shortLbl)
                    val actIntent = Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("widget_action", "qs:$i")
                    }
                    val pi = PendingIntent.getActivity(
                        context, 331 + i, actIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(slotIds[i], pi)
                } else {
                    views.setViewVisibility(slotIds[i], View.INVISIBLE)
                }
            }
            mgr.updateAppWidget(widgetId, views)
        }
    }
}
