package com.agent.mobile.ui.settings.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Balance
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.vector.ImageVector
import com.agent.mobile.agent.AutonomousAgentEngine
import com.agent.mobile.data.model.SecurityPreset

/** The icon of a security preset, the same in the chat, the settings and the menus. */
val SecurityPreset.icon: ImageVector
    get() = when (this) {
        SecurityPreset.AUTONOMOUS -> Icons.Default.SmartToy
        SecurityPreset.BALANCED -> Icons.Default.Balance
        SecurityPreset.DEFAULT -> Icons.Default.Shield
        SecurityPreset.FULL_MACHINE -> Icons.Default.Storage
        SecurityPreset.CUSTOM -> Icons.Default.Tune
    }

/**
 * Autonomous never asks, so the user confirms that once. Shown when Autonomous is selected (it is
 * the default) but not confirmed yet: accepting switches it on for good, declining selects
 * Balanced, which behaves as Autonomous did before. Nothing runs without asking until then.
 */
@Composable
fun AutonomyConfirmation(engine: AutonomousAgentEngine) {
    val preset by engine.securityPreset.collectAsState()
    val confirmed by engine.autonomyConfirmed.collectAsState()
    if (preset != SecurityPreset.AUTONOMOUS || confirmed) return
    UnattendedOptInDialog(
        onAccept = { engine.confirmAutonomy() },
        onDecline = { engine.setSecurityPreset(SecurityPreset.BALANCED) },
        // Only an answer decides: a stray tap next to the dialog must not change the mode.
        onDismiss = {}
    )
}
