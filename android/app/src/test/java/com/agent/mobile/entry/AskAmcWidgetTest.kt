package com.agent.mobile.entry

import android.app.Application
import android.appwidget.AppWidgetManager
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.agent.mobile.R
import com.agent.mobile.agent.RunMode
import com.agent.mobile.agent.RunRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AskAmcWidgetTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun aTapStartsANewTaskAndStopShowsOnlyWhileAgentsWork() {
        val id = shadowOf(AppWidgetManager.getInstance(app)).createWidget(AskAmcWidget::class.java, R.layout.widget_ask_amc)
        val view = shadowOf(AppWidgetManager.getInstance(app)).getViewFor(id)
        val status = view.findViewById<TextView>(R.id.widget_status)
        val stop = view.findViewById<View>(R.id.widget_stop)
        assertEquals("Tap to start a new task", status.text.toString())
        assertEquals(View.GONE, stop.visibility)

        view.findViewById<View>(R.id.widget_root).performClick()
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(EntryIntents.ACTION_NEW_TASK, opened.action)
        assertEquals(ShortcutRelayActivity::class.java.name, opened.component?.className)

        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        var stopped = false
        AskAmcWidget.follow(app, scope)
        RunRegistry.register(RunRegistry.ActiveRun("w1", "Task", RunMode.UNATTENDED, "test", null, true)) { stopped = true }
        try {
            assertEquals("1 task is running", status.text.toString())
            assertEquals(View.VISIBLE, stop.visibility)
            stop.performClick()
            assertEquals(EntryIntents.ACTION_STOP_ALL, shadowOf(app).nextStartedActivity.action)
            assertFalse("Only the relay stops runs", stopped)
        } finally {
            RunRegistry.unregister("w1")
            scope.cancel()
        }
        assertEquals(View.GONE, stop.visibility)
    }
}
