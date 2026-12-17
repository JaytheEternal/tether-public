package com.jaytheeternal.tether

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.widget.RemoteViews

/**
 * The home screen widget: the note Claude last put there (set_widget_text), and a status line with
 * Tether's last check-in and driving mode. Tapping the note opens the Claude app; tapping the status
 * line checks in now.
 */
class TetherWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = update(context)

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            SyncEngine.requestFull()
            SyncEngine.syncAsync(context)
        }
    }

    companion object {
        const val ACTION_REFRESH = "com.jaytheeternal.tether.WIDGET_REFRESH"
        private const val CLAUDE_APP = "com.anthropic.claude"

        fun update(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, TetherWidget::class.java))
            if (ids.isEmpty()) return
            val prefs = Prefs(context)
            val views = RemoteViews(context.packageName, R.layout.widget)
            views.setTextViewText(R.id.widget_title, prefs.widgetTitle.ifBlank { "Claude" })
            views.setTextViewText(R.id.widget_body, prefs.widgetText.ifBlank { "Nothing from Claude yet." })

            val parts = mutableListOf<String>()
            parts += when {
                prefs.paused -> "Tether paused"
                prefs.lastSyncOk == 0L -> "Not synced yet"
                else -> "Synced " + DateUtils.getRelativeTimeSpanString(prefs.lastSyncOk, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            }
            if (prefs.drivingOn) parts += "Driving"
            views.setTextViewText(R.id.widget_status, parts.joinToString(" · ") + " · tap to sync")

            val open = context.packageManager.getLaunchIntentForPackage(CLAUDE_APP)
                ?: Intent(context, MainActivity::class.java)
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            views.setOnClickPendingIntent(
                R.id.widget_body,
                PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
            views.setOnClickPendingIntent(
                R.id.widget_title,
                PendingIntent.getActivity(context, 2, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
            val refresh = Intent(context, TetherWidget::class.java).setAction(ACTION_REFRESH)
            views.setOnClickPendingIntent(
                R.id.widget_status,
                PendingIntent.getBroadcast(context, 3, refresh, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
            manager.updateAppWidget(ids, views)
        }
    }
}
