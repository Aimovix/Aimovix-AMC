package com.agent.mobile.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.graphics.Rect
import android.os.Handler
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.agent.mobile.agent.PhoneActionResult
import com.agent.mobile.agent.PhoneTools
import com.agent.mobile.agent.RunMode
import com.agent.mobile.data.model.ToolCall
import com.agent.mobile.data.storage.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** The screen a test shows, and what the agent did to it. */
private object FakeScreen {
    @Volatile var root: AccessibilityNodeInfo? = null
    /** Called for each gesture; may change [root]. */
    @Volatile var onGesture: (GestureDescription) -> Unit = {}
    val gestures = java.util.concurrent.CopyOnWriteArrayList<GestureDescription>()

    fun show(vararg texts: String, pkg: String = "com.example.notes", clickable: Boolean = true) {
        val node = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            className = "android.widget.FrameLayout"
            setBoundsInScreen(Rect(0, 0, 320, 470))
            isVisibleToUser = true
        }
        texts.forEachIndexed { i, text ->
            shadowOf(node).addChild(AccessibilityNodeInfo.obtain().apply {
                packageName = pkg
                className = "android.widget.Button"
                this.text = text
                isClickable = clickable
                isVisibleToUser = true
                isEnabled = true
                setBoundsInScreen(Rect(20, 60 + i * 50, 300, 100 + i * 50))
            })
        }
        root = node
    }
}

@Implements(AccessibilityService::class)
class FakeScreenService : ShadowAccessibilityService() {
    @Implementation
    fun getRootInActiveWindow(): AccessibilityNodeInfo? = FakeScreen.root

    @Implementation(minSdk = 33)
    fun getRootInActiveWindow(@Suppress("UNUSED_PARAMETER") prefetch: Int): AccessibilityNodeInfo? = FakeScreen.root

    @Implementation
    override fun dispatchGesture(
        gesture: GestureDescription, callback: AccessibilityService.GestureResultCallback?, handler: Handler?
    ): Boolean {
        FakeScreen.gestures += gesture
        FakeScreen.onGesture(gesture)
        callback?.onCompleted(gesture)
        return true
    }
}

/** The phone controller against a fake screen: what the tools do and what the model gets to see. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], shadows = [FakeScreenService::class])
class PhoneControllerScreenTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var service: PhoneControlService
    private lateinit var controller: AndroidPhoneController
    private val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    @Before
    fun setUp() {
        FakeScreen.gestures.clear()
        FakeScreen.onGesture = {}
        service = Robolectric.setupService(PhoneControlService::class.java)
        PhoneControlService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service)
        assertSame(service, PhoneControlService.instance)
        val store = app.getSharedPreferences("phone_screen_test", Context.MODE_PRIVATE)
        store.edit().clear().commit()
        controller = AndroidPhoneController(app, PreferenceManager(app, store))
        shadowOf(power).setIsInteractive(true)
    }

    @After
    fun tearDown() {
        service.onDestroy()
        FakeScreen.root = null
    }

    /** Runs a tool while the clock moves on (Robolectric's clock stands still by itself). */
    private fun run(name: String, vararg args: Pair<String, String>, mode: RunMode = RunMode.INTERACTIVE, runId: String = "r1"): PhoneActionResult {
        val job = CoroutineScope(Dispatchers.Default).async { controller.execute(ToolCall(name = name, arguments = args.toMap()), mode, emptySet(), runId) }
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!job.isCompleted) {
            check(System.nanoTime() < deadline) { "$name did not finish" }
            ShadowSystemClock.advanceBy(Duration.ofMillis(20))
            Thread.sleep(1)
        }
        return runBlocking { job.await() }
    }

    private fun strokes(g: GestureDescription) = (0 until g.strokeCount).map { g.getStroke(it) }

    @Test
    fun scrollUntilFindsAnEntryFurtherDownInOneCall() {
        FakeScreen.show("Anna", "Ben")
        val pages = ArrayDeque(listOf(arrayOf("Carl", "Dora"), arrayOf("Emil", "Zoe")))
        FakeScreen.onGesture = { pages.removeFirstOrNull()?.let { FakeScreen.show(*it) } }
        val r = run(PhoneTools.SCREEN_SCROLL, "direction" to "down", "until" to "Zoe")
        assertTrue(r.text, r.ok)
        assertTrue(r.text, r.text.startsWith("Scrolled down 2x"))
        assertTrue("The screen with the entry is returned", r.text.contains("\"Zoe\" (click)") || r.text.contains("Emil"))
        assertEquals(2, FakeScreen.gestures.size)

        val again = run(PhoneTools.SCREEN_SCROLL, "direction" to "down", "until" to "Zoe")
        assertTrue(again.text, again.text.contains("already on the screen"))
        assertEquals("Nothing was scrolled", 2, FakeScreen.gestures.size)
    }

    @Test
    fun scrollUntilStopsAtTheEndOfTheListAndShowsIt() {
        FakeScreen.show("Anna", "Ben")
        val r = run(PhoneTools.SCREEN_SCROLL, "direction" to "down", "until" to "Zoe")
        assertFalse(r.ok)
        assertTrue(r.text, r.text.contains("the end of the list is reached"))
        assertTrue("The model sees where it ended", r.text.contains("Ben"))
        assertEquals(1, FakeScreen.gestures.size)
    }

    @Test
    fun scrollUntilStopsWhenAnotherAppComesToTheFront() {
        FakeScreen.show("Anna")
        FakeScreen.onGesture = { FakeScreen.show("Zoe", pkg = "com.example.other") }
        val r = run(PhoneTools.SCREEN_SCROLL, "direction" to "down", "until" to "Zoe")
        assertFalse(r.text, r.ok)
        assertTrue(r.text, r.text.contains("Another screen came to the front"))
    }

    @Test
    fun aDoubleTapIsTwoTapsInOneGesture() {
        FakeScreen.show("Photo")
        FakeScreen.onGesture = { FakeScreen.show("Photo", "Liked") }
        val r = run(PhoneTools.SCREEN_TAP, "target" to "Photo", "double_tap" to "true")
        assertTrue(r.text, r.ok && r.text.startsWith("Double-tapped"))
        assertFalse(r.text, r.text.contains("has not changed"))
        val taps = strokes(FakeScreen.gestures.single())
        assertEquals(2, taps.size)
        assertTrue("One after the other", taps[1].startTime > taps[0].startTime + taps[0].duration)
    }

    @Test
    fun aTapWithoutEffectIsReported() {
        FakeScreen.show("Save", clickable = false)
        val r = run(PhoneTools.SCREEN_TAP, "target" to "Save")
        assertTrue(r.text, r.ok)
        assertTrue(r.text, r.text.contains("The screen has not changed so far"))
    }

    @Test
    fun zoomingMovesTwoFingersApartOrTogether() {
        FakeScreen.show("Map")
        assertTrue(run(PhoneTools.SCREEN_ZOOM, "direction" to "in").ok)
        assertTrue(run(PhoneTools.SCREEN_ZOOM, "direction" to "out").ok)
        fun distance(g: GestureDescription, end: Boolean): Float {
            val x = strokes(g).map { s ->
                val m = android.graphics.PathMeasure(s.path, false)
                FloatArray(2).also { m.getPosTan(if (end) m.length else 0f, it, null) }[0]
            }
            return kotlin.math.abs(x[0] - x[1])
        }
        assertEquals(listOf(2, 2), FakeScreen.gestures.map { it.strokeCount })
        assertTrue(distance(FakeScreen.gestures[0], end = true) >= distance(FakeScreen.gestures[0], end = false))
        assertTrue(distance(FakeScreen.gestures[1], end = true) <= distance(FakeScreen.gestures[1], end = false))
    }

    @Test
    fun aRunMayWakeTheDisplayOnlyAtItsStartAndNeverPastTheLockScreen() {
        FakeScreen.show("Anna")
        shadowOf(power).setIsInteractive(false)
        shadowOf(keyguard).setKeyguardLocked(true)
        val locked = run(PhoneTools.SCREEN_READ, runId = "locked")
        assertFalse(locked.ok)
        assertTrue(locked.text, locked.text.contains("display is off"))
        assertNull("No wake lock behind the lock screen", org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock())

        controller.endRun("locked") // releases the screen for the next run
        shadowOf(keyguard).setKeyguardLocked(false)
        run(PhoneTools.SCREEN_READ, runId = "fresh")
        val first = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()
        assertNotNull(first)
        // Robolectric does not switch the display on; the user does, and then switches it off again.
        shadowOf(power).setIsInteractive(true)
        assertTrue(run(PhoneTools.SCREEN_READ, runId = "fresh").text.contains("Anna"))
        shadowOf(power).setIsInteractive(false)
        assertTrue(run(PhoneTools.SCREEN_READ, runId = "fresh").transient)
        assertSame("Switched off by the user: stays off", first, org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock())
    }

    @Test
    fun openingALinkReturnsThePageOnlyWherePhoneControlIsAllowed() {
        val browser = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = "com.example.browser"; name = "Main"; applicationInfo = android.content.pm.ApplicationInfo().also { it.packageName = "com.example.browser" } }
        }
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).addResolveInfoForIntent(
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://example.com/x")), browser
        )
        FakeScreen.show("Example Domain", pkg = "com.example.browser")
        val shown = run(PhoneTools.OPEN_URL, "url" to "https://example.com/x")
        assertTrue(shown.text, shown.ok && shown.text.contains("open example.com") && shown.text.contains("Example Domain"))
        // Telegram: phone control is off there by default, so the screen stays private.
        val remote = run(PhoneTools.OPEN_URL, "url" to "https://example.com/x", mode = RunMode.REMOTE, runId = "r2")
        assertTrue(remote.text, remote.ok)
        assertFalse(remote.text, remote.text.contains("Example Domain"))
        // A private app that opened from the link is not shown without an approval.
        FakeScreen.show("Secret chat", pkg = "com.whatsapp")
        val private = run(PhoneTools.OPEN_URL, "url" to "https://example.com/x")
        assertFalse(private.text, private.text.contains("Secret chat"))
    }

    @Test
    fun whatTheseToolsReturnIsMarkedAsUntrusted() {
        assertTrue(PhoneTools.UNTRUSTED_OUTPUT.containsAll(PhoneTools.OPENS_SCREEN))
    }
}
