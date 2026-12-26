package com.agent.mobile.service

import android.os.Looper
import com.agent.mobile.agent.RunMode
import com.agent.mobile.agent.RunRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** #20: the wake lock is held only while an agent run works. */
@RunWith(RobolectricTestRunner::class)
class ForegroundServiceWakeLockTest {

    @Test
    fun wakeLockFollowsActiveRuns() {
        val controller = Robolectric.buildService(AgentForegroundService::class.java).create()
        val service = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Idle: no wake lock", service.holdsWakeLock)

        RunRegistry.register(RunRegistry.ActiveRun("w1", "Backup", RunMode.UNATTENDED, "SCHEDULE", null, unattended = true)) {}
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("A run is working: wake lock held", service.holdsWakeLock)

        RunRegistry.unregister("w1")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Run ended: wake lock released", service.holdsWakeLock)
        controller.destroy()
    }

    /** A run longer than the lock's own time limit keeps the phone awake: the lock is renewed. */
    @Test
    fun wakeLockIsRenewedDuringLongRuns() {
        val controller = Robolectric.buildService(AgentForegroundService::class.java).create()
        val service = controller.get()
        RunRegistry.register(RunRegistry.ActiveRun("w2", "Long job", RunMode.UNATTENDED, "SCHEDULE", null, unattended = true)) {}
        try {
            repeat(5) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(61))
                assertTrue("Still held after ${it + 1} h", service.holdsWakeLock)
            }
        } finally {
            RunRegistry.unregister("w2")
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(service.holdsWakeLock)
        controller.destroy()
    }

    /** Starting the service again during a run must not replace the run in the notification. */
    @Test
    fun theNotificationShowsTheRunningTask() {
        RunRegistry.register(RunRegistry.ActiveRun("w3", "Nightly backup", RunMode.UNATTENDED, "SCHEDULE", null, unattended = true)) {}
        val controller = Robolectric.buildService(AgentForegroundService::class.java).create().startCommand(0, 1)
        try {
            val extras = shadowOf(controller.get()).lastForegroundNotification.extras
            assertTrue(extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("Nightly backup"))
        } finally {
            RunRegistry.unregister("w3")
            controller.destroy()
        }
    }
}
