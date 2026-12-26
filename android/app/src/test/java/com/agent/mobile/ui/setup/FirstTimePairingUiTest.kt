package com.agent.mobile.ui.setup

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.agent.mobile.core.termux.TermuxRunCommand
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The pairing step explains the one line Termux needs before the first try, not after it failed. */
@RunWith(RobolectricTestRunner::class)
class FirstTimePairingUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun theLineIsShownFirstAndDisappearsOnceTermuxAcceptsCommands() {
        var facts by mutableStateOf(
            SetupFacts(true, true, true, true, bridgeConnected = false, externalApps = TermuxRunCommand.ExternalApps.UNKNOWN)
        )
        val actions = mutableListOf<SetupStep>()
        var pairNow = 0
        compose.setContent {
            SetupChecklist(
                facts = facts, busy = false, notice = null, onAction = { actions += it }, onInstallBridge = {},
                onContinueToChat = {}, modifier = Modifier.verticalScroll(rememberScrollState()), onPairNow = { pairNow++ }
            )
        }
        compose.onNodeWithText(TermuxRunCommand.FIRST_TIME_COMMAND).assertExists()
        compose.onNodeWithText("Copy and open Termux").performScrollTo().performClick()
        assertEquals(listOf(SetupStep.PAIRED), actions)
        compose.onNodeWithText("I did this already: pair now").performScrollTo().performClick()
        assertEquals(1, pairNow)

        facts = facts.copy(externalApps = TermuxRunCommand.ExternalApps.ALLOWED)
        compose.waitForIdle()
        compose.onNodeWithText(TermuxRunCommand.FIRST_TIME_COMMAND).assertDoesNotExist()
        compose.onNodeWithText("Start & pair").assertExists()
    }
}
