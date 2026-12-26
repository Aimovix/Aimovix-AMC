package com.agent.mobile.core.termux

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.agent.mobile.data.network.TermuxBridgeClient
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class TermuxRunCommandTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    private fun installTermux() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = TermuxRunCommand.TERMUX_PACKAGE })
    }

    private fun grantPermission() = shadowOf(app).grantPermissions(TermuxRunCommand.PERMISSION)

    @Test
    fun availabilityReflectsTermuxAndPermission() {
        assertEquals(TermuxRunCommand.Availability.TERMUX_MISSING, TermuxRunCommand.availability(app))
        installTermux()
        assertEquals(TermuxRunCommand.Availability.PERMISSION_MISSING, TermuxRunCommand.availability(app))
        grantPermission()
        assertEquals(TermuxRunCommand.Availability.READY, TermuxRunCommand.availability(app))
    }

    @Test
    fun intentTargetsRunCommandServiceWithBashScript() {
        val intent = TermuxRunCommand.buildIntent("amc start", background = true, label = "x", resultIntent = null)
        assertEquals("com.termux.RUN_COMMAND", intent.action)
        assertEquals("com.termux.app.RunCommandService", intent.component?.className)
        assertEquals(TermuxRunCommand.BASH, intent.getStringExtra("com.termux.RUN_COMMAND_PATH"))
        assertArrayEquals(arrayOf("-lc", "amc start"), intent.getStringArrayExtra("com.termux.RUN_COMMAND_ARGUMENTS"))
        assertTrue(intent.getBooleanExtra("com.termux.RUN_COMMAND_BACKGROUND", false))
    }

    @Test
    fun startDoesNothingWithoutPermission() {
        installTermux()
        assertFalse(TermuxRunCommand.start(app, "amc start"))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun runReturnsTheResultTermuxSendsBack() = runBlocking {
        installTermux()
        grantPermission()
        val token = "a".repeat(64)
        val call = async { TermuxRunCommand.run(app, TermuxRunCommand.FETCH_TOKEN_SCRIPT, timeoutMs = 5_000) }

        var sent: Intent? = null
        withTimeout(3_000) {
            while (sent == null) {
                sent = shadowOf(app).nextStartedService
                if (sent == null) delay(10)
            }
        }
        @Suppress("DEPRECATION")
        val pending = sent!!.getParcelableExtra<PendingIntent>("com.termux.RUN_COMMAND_PENDING_INTENT")
        assertNotNull(pending)
        val requestId = shadowOf(pending).savedIntent.getStringExtra(TermuxRunCommand.EXTRA_REQUEST_ID)
        TermuxRunCommand.onResult(requestId, Bundle().apply {
            putString("stdout", "AMC bridge is already running.\n$token\n")
            putString("stderr", "")
            putInt("exitCode", 0)
            putInt("err", -1)
        })
        val result = call.await()
        assertNotNull(result)
        assertTrue(result!!.ok)
        assertEquals(token, TermuxRunCommand.extractToken(result.stdout))
    }

    @Test
    fun runTimesOutWhenTermuxDoesNotAnswer() = runBlocking {
        installTermux()
        grantPermission()
        assertNull(TermuxRunCommand.run(app, "true", timeoutMs = 200))
    }

    @Test
    fun parseResultReportsTermuxErrors() {
        val r = TermuxRunCommand.parseResult(Bundle().apply {
            putInt("err", 2)
            putString("errmsg", "allow-external-apps property is not set to true")
        })
        assertFalse(r.ok)
        assertTrue(r.errMessage.contains("allow-external-apps"))
        assertFalse(TermuxRunCommand.parseResult(null).ok)
    }

    @Test
    fun extractTokenIgnoresOtherOutput() {
        assertNull(TermuxRunCommand.extractToken("No token found. Start the bridge first."))
        assertEquals("ab".repeat(32), TermuxRunCommand.extractToken("hello\n${"ab".repeat(32)}\n"))
    }

    @Test
    fun bridgeStarterIsRateLimited() {
        installTermux()
        grantPermission()
        var now = 1_000_000L
        val starter = BridgeStarter(app) { now }
        val bridge = TermuxBridgeClient(token = "t")
        assertTrue(starter.kick(bridge))
        assertFalse("Second kick within the interval is skipped", starter.kick(bridge))
        now += BridgeStarter.MIN_INTERVAL_MS + 1
        assertTrue(starter.kick(bridge))
        val started = shadowOf(app).nextStartedService
        assertTrue(started.getStringArrayExtra("com.termux.RUN_COMMAND_ARGUMENTS")!![1].contains("amc start-silent"))
    }

    // --- "allow-external-apps" (Termux refuses every command until it is on) ---------------------

    private val refusal = Bundle().apply {
        putInt("err", 2)
        // The text of Termux 0.118.3.
        putString(
            "errmsg",
            "RunCommandService requires `allow-external-apps` property to be set to `true` in `~/.termux/termux.properties` file."
        )
    }

    private fun answer(bundle: Bundle) = TermuxResultReceiver().onReceive(
        app, Intent().putExtra(TermuxRunCommand.EXTRA_REQUEST_ID, "x").putExtra(TermuxRunCommand.RESULT_BUNDLE, bundle)
    )

    @Test
    fun aRefusalIsRememberedUntilTermuxAcceptsACommand() {
        assertEquals(TermuxRunCommand.ExternalApps.UNKNOWN, TermuxRunCommand.externalApps(app))
        answer(refusal)
        assertEquals(TermuxRunCommand.ExternalApps.REFUSED, TermuxRunCommand.externalApps(app))
        answer(Bundle().apply { putInt("err", 1); putString("errmsg", "Termux crashed") })
        assertEquals("Other errors say nothing about it", TermuxRunCommand.ExternalApps.REFUSED, TermuxRunCommand.externalApps(app))
        answer(Bundle().apply { putInt("err", -1); putInt("exitCode", 127) })
        assertEquals("It ran, even if amc is missing", TermuxRunCommand.ExternalApps.ALLOWED, TermuxRunCommand.externalApps(app))
    }

    @Test
    fun theBridgeIsNotStartedAgainAndAgainAfterARefusal() {
        installTermux()
        grantPermission()
        var now = 1_000_000L
        val starter = BridgeStarter(app) { now }
        val bridge = TermuxBridgeClient(token = "t")
        assertTrue(starter.kick(bridge))
        answer(refusal)
        now += BridgeStarter.MIN_INTERVAL_MS + 1
        assertFalse("Every try would show an error notification in Termux", starter.kick(bridge))
        answer(Bundle().apply { putInt("err", -1); putInt("exitCode", 0) })
        assertTrue(starter.kick(bridge))
    }

    @Test
    fun startAlsoAsksForAnAnswer() {
        installTermux()
        grantPermission()
        assertTrue(TermuxRunCommand.start(app, "amc start"))
        assertTrue(shadowOf(app).nextStartedService.hasExtra("com.termux.RUN_COMMAND_PENDING_INTENT"))
    }

    /** Runs [command] in a real shell with an own home folder and stand-ins for the Termux tools. */
    private fun shell(command: String, properties: String?, amcInstalled: Boolean): Pair<String, java.io.File> {
        val home = java.nio.file.Files.createTempDirectory("termux").toFile()
        val bin = java.io.File(home, "bin").apply { mkdirs() }
        fun tool(name: String, body: String) = java.io.File(bin, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        tool("termux-reload-settings", "exit 0")
        tool("curl", "while [ \"$1\" != \"-o\" ]; do shift; done; echo 'echo installed' > \"$2\"")
        if (amcInstalled) tool("amc", "exit 0")
        properties?.let { java.io.File(home, ".termux").mkdirs(); java.io.File(home, ".termux/termux.properties").writeText(it) }
        val process = ProcessBuilder("bash", "-c", command).redirectErrorStream(true)
            .apply { environment()["HOME"] = home.path; environment()["PATH"] = bin.path + ":" + environment()["PATH"] }.start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
        return output to home
    }

    private fun allowed(home: java.io.File): String? = java.util.Properties().apply {
        java.io.File(home, ".termux/termux.properties").reader().use { load(it) }
    }.getProperty("allow-external-apps")

    @Test
    fun theAllowCommandWorksWhateverTheFileHolds() {
        val cases = listOf(
            null, "", "# allow-external-apps = true", "bell-character = ignore", "allow-external-apps = false\n",
            "allow-external-apps = true\nallow-external-apps = false", "  allow-external-apps=true\n"
        )
        cases.forEach { before ->
            val (_, home) = shell(TermuxRunCommand.ALLOW_EXTERNAL_APPS_COMMAND, before, amcInstalled = true)
            assertEquals("before: $before", "true", allowed(home))
            if (before?.startsWith("bell") == true) {
                assertTrue(java.io.File(home, ".termux/termux.properties").readText().contains("bell-character = ignore\n"))
            }
            home.deleteRecursively()
        }
    }

    @Test
    fun theFirstTimeCommandAllowsAmcAndInstallsTheBridgeOnlyWhenItIsMissing() {
        val (fresh, home) = shell(TermuxRunCommand.FIRST_TIME_COMMAND, null, amcInstalled = false)
        assertEquals("true", allowed(home))
        assertTrue(fresh, fresh.contains("installed"))
        val (again, second) = shell(TermuxRunCommand.FIRST_TIME_COMMAND, null, amcInstalled = true)
        assertEquals("true", allowed(second))
        assertFalse(again, again.contains("installed"))
        home.deleteRecursively()
        second.deleteRecursively()
    }
}
