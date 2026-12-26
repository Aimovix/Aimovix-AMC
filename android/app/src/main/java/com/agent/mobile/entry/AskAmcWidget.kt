package com.agent.mobile.entry

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.agent.mobile.R
import com.agent.mobile.agent.RunRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Home screen widget: a tap opens AMC with a new task, and while agents work it says how many and
 * shows a Stop button. Uses the same relay as the launcher shortcuts, so it has no other powers.
 */
class AskAmcWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, views(context, RunRegistry.active.value.size))
    }

    companion object {
        /** Keeps placed widgets up to date while this process lives. */
        fun follow(context: Context, scope: CoroutineScope) {
            scope.launch {
                RunRegistry.active.map { it.size }.distinctUntilChanged().collect { running -> update(context, running) }
            }
        }

        private fun update(context: Context, running: Int) {
            try {
                val manager = AppWidgetManager.getInstance(context) ?: return
                val ids = manager.getAppWidgetIds(ComponentName(context, AskAmcWidget::class.java))
                if (ids.isNotEmpty()) manager.updateAppWidget(ids, views(context, running))
            } catch (e: Exception) {
                // A widget is a convenience: it must never disturb a run.
                Log.w("AskAmcWidget", "Could not update the widget: ${e.message}")
            }
        }

        internal fun views(context: Context, running: Int): RemoteViews =
            RemoteViews(context.packageName, R.layout.widget_ask_amc).apply {
                setTextViewText(
                    R.id.widget_status,
                    if (running == 0) context.getString(R.string.widget_ready)
                    else context.resources.getQuantityString(R.plurals.widget_running, running, running)
                )
                setViewVisibility(R.id.widget_stop, if (running == 0) View.GONE else View.VISIBLE)
                setOnClickPendingIntent(R.id.widget_root, relay(context, EntryIntents.ACTION_NEW_TASK))
                setOnClickPendingIntent(R.id.widget_stop, relay(context, EntryIntents.ACTION_STOP_ALL))
            }

        private fun relay(context: Context, action: String): PendingIntent = PendingIntent.getActivity(
            context,
            0, // the actions differ, so these are two pending intents
            Intent(context, ShortcutRelayActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
