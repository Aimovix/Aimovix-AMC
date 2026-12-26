package com.agent.mobile.ui.settings.components

import com.agent.mobile.data.model.SecurityPreset
import com.agent.mobile.security.CommandSecurityFilter
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class PolicySimulatorTest {

    @Before
    fun resetCustomRules() {
        CommandSecurityFilter.setCustomRules(emptyList(), emptyList(), false)
    }

    /** Every supervised mode asks; Autonomous never does: its rules run or skip the action. */
    private fun assertAsksExceptInAutonomous(command: String, autonomous: PolicyVerdict) {
        verdicts(command).forEach { (preset, verdict) ->
            assertEquals("$command in $preset", if (preset == SecurityPreset.AUTONOMOUS) autonomous else PolicyVerdict.ASKS, verdict)
        }
    }

    @Test
    fun autonomousNeverAsksWhateverTheCommand() {
        val commands = listOf(
            "termux-sms-send -n 1 hi", "termux-telephony-call 0123", "rm -r ~/x", "termux-camera-photo ~/a.jpg", "termux-location",
            "screen_tap Send @com.whatsapp", "screen_tap \"Buy now\" @com.example.shop", "open_app com.whatsapp", "notifications_list",
            "privileged_shell pm uninstall com.example.game", "clipboard get", "kill 1234", "some-unknown-tool --x"
        )
        commands.forEach { cmd ->
            assertNotEquals(cmd, PolicyVerdict.ASKS, verdicts(cmd)[SecurityPreset.AUTONOMOUS])
            assertNotEquals(cmd, PolicyVerdict.ASKS, PolicySimulator.evaluate(cmd, remoteScreenControl = true, autonomyActive = true)!!.remote)
        }
    }

    @Test
    fun autonomousFollowsTheUsersRules() {
        assertEquals(PolicyVerdict.REFUSED, verdicts("termux-telephony-call 0123")[SecurityPreset.AUTONOMOUS])
        val everything = com.agent.mobile.unattended.UnattendedSettings(
            allowed = com.agent.mobile.unattended.UnattendedCategory.entries.toSet()
        )
        fun withAll(cmd: String) = PolicySimulator.evaluate(cmd, rules = everything)!!.verdicts
            .single { it.preset == SecurityPreset.AUTONOMOUS }.verdict
        assertEquals(PolicyVerdict.RUNS, withAll("termux-telephony-call 0123"))
        assertEquals("The floor stays", PolicyVerdict.BLOCKED, withAll("am start -n com.agent.mobile/.MainActivity"))
        assertEquals("The floor stays", PolicyVerdict.BLOCKED, withAll("rm -rf /"))
    }

    private fun verdicts(command: String): Map<SecurityPreset, PolicyVerdict> =
        PolicySimulator.evaluate(command)!!.verdicts.associate { it.preset to it.verdict }

    @Test
    fun emptyCommandHasNoVerdict() {
        assertNull(PolicySimulator.evaluate("   "))
    }

    @Test
    fun destructiveCommandIsBlockedInEveryMode() {
        verdicts("rm -rf /").values.forEach { assertEquals(PolicyVerdict.BLOCKED, it) }
    }

    @Test
    fun smsAsksInEveryModeButAutonomous() {
        assertAsksExceptInAutonomous("termux-sms-send -n 0123456 \"Hi\"", PolicyVerdict.RUNS)
    }

    @Test
    fun deletingASingleHomeFileRunsInBalancedButARecursiveDeleteAsks() {
        val v = verdicts("rm ~/old-notes.txt")
        assertEquals(PolicyVerdict.RUNS, v[SecurityPreset.BALANCED])
        assertEquals(PolicyVerdict.ASKS, v[SecurityPreset.DEFAULT])
        assertEquals(PolicyVerdict.RUNS, v[SecurityPreset.AUTONOMOUS])
        val r = verdicts("rm -r ~/old-project")
        assertEquals(PolicyVerdict.ASKS, r[SecurityPreset.BALANCED])
        assertEquals(PolicyVerdict.ASKS, verdicts("rm ~/storage/shared/DCIM/a.jpg")[SecurityPreset.BALANCED])
    }

    @Test
    fun packageInstallRunsInBalancedButAsksInSupervised() {
        val v = verdicts("pkg install -y jq")
        assertEquals(PolicyVerdict.RUNS, v[SecurityPreset.BALANCED])
        assertEquals(PolicyVerdict.ASKS, v[SecurityPreset.DEFAULT])
    }

    @Test
    fun unrecognizedCommandsAskInSupervisedMode() {
        assertEquals(PolicyVerdict.ASKS, verdicts("cat ~/notes.txt")[SecurityPreset.DEFAULT])
    }

    @Test
    fun reasonComesFromTheFilter() {
        assertTrue(PolicySimulator.evaluate("rm ~/old.txt")!!.reason.contains("deletion", ignoreCase = true))
    }

    // --- Phone control tools ------------------------------------------------------------------

    @Test
    fun sendingInWhatsAppAsksInEveryModeButAutonomous() {
        assertAsksExceptInAutonomous("screen_tap Send @com.whatsapp", PolicyVerdict.RUNS)
        assertTrue(PolicySimulator.evaluate("screen_tap Send @com.whatsapp")!!.reason.contains("Sends a message"))
    }

    @Test
    fun openingABankingAppIsBlockedEverywhere() {
        verdicts("open_app Sparkasse").values.forEach { assertEquals(PolicyVerdict.BLOCKED, it) }
        verdicts("open_app com.x8bit.bitwarden").values.forEach { assertEquals(PolicyVerdict.BLOCKED, it) }
    }

    @Test
    fun readingAnOrdinaryScreenRunsInBalancedAndAsksInSupervised() {
        val v = verdicts("screen_read @com.android.chrome")
        assertEquals(PolicyVerdict.RUNS, v[SecurityPreset.BALANCED])
        assertEquals(PolicyVerdict.ASKS, v[SecurityPreset.DEFAULT])
        assertEquals(PolicyVerdict.RUNS, v[SecurityPreset.AUTONOMOUS])
    }

    @Test
    fun screenToolsAreOffInTelegramByDefaultAndAskWhenEnabled() {
        assertEquals(PolicyVerdict.OFF, PolicySimulator.evaluate("screen_read @com.android.chrome")!!.remote)
        assertEquals(PolicyVerdict.ASKS, PolicySimulator.evaluate("screen_read @com.android.chrome", remoteScreenControl = true)!!.remote)
        assertNull("shell commands have no separate remote row", PolicySimulator.evaluate("ls")!!.remote)
    }

    @Test
    fun messengerReadingExplainsTheOnePerTaskApproval() {
        val r = PolicySimulator.evaluate("open_app com.whatsapp")!!
        assertAsksExceptInAutonomous("open_app com.whatsapp", PolicyVerdict.RUNS)
        assertNotNull(r.grantNote)
    }

    @Test
    fun passwordTypingAndSettingsChangesAskInEveryModeButAutonomous() {
        assertAsksExceptInAutonomous("screen_type hunter2 password=true @com.example.shop", PolicyVerdict.REFUSED)
        assertAsksExceptInAutonomous("screen_tap Wi-Fi @com.android.settings", PolicyVerdict.RUNS)
    }

    @Test
    fun parsesToolSyntax() {
        val (call, ctx) = PolicySimulator.parseTool("screen_tap \"Add to list\" @com.example.shop")
        assertEquals("screen_tap", call.name)
        assertEquals("Add to list", call.arguments["target"])
        assertEquals("com.example.shop", ctx.foregroundPackage)
        assertEquals("Add to list", ctx.target!!.label)
    }

    @Test
    fun everyPhoneToolCanBeSimulated() {
        com.agent.mobile.agent.PhoneTools.DEFINITIONS.forEach { def ->
            assertNotNull(def.name, PolicySimulator.evaluate(def.name + " x @com.example.app"))
        }
    }

    @Test
    fun executeCommandPrefixIsCheckedAsShell() {
        verdicts("execute_command rm -rf /").values.forEach { assertEquals(PolicyVerdict.BLOCKED, it) }
    }

    @Test
    fun alarmsRunInBalancedAndClipboardAsks() {
        assertEquals(PolicyVerdict.RUNS, verdicts("set_alarm hour=7 minute=30")[SecurityPreset.BALANCED])
        assertEquals(PolicyVerdict.ASKS, verdicts("clipboard get")[SecurityPreset.BALANCED])
        verdicts("open_url javascript:alert(1)").values.forEach { assertEquals(PolicyVerdict.BLOCKED, it) }
    }

    @Test
    fun privilegedShellIsSimulated() {
        val read = verdicts("privileged_shell settings get global airplane_mode_on")
        assertEquals(PolicyVerdict.ASKS, read[SecurityPreset.BALANCED])
        assertEquals(PolicyVerdict.RUNS, read[SecurityPreset.AUTONOMOUS])
        assertAsksExceptInAutonomous("privileged_shell pm uninstall com.example.game", PolicyVerdict.REFUSED)
        verdicts("privileged_shell rm -rf /").values.forEach { assertEquals(PolicyVerdict.BLOCKED, it) }
    }
}
