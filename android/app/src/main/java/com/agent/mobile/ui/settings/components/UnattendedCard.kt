package com.agent.mobile.ui.settings.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agent.mobile.unattended.UnattendedCategory
import com.agent.mobile.unattended.UnattendedLimits
import com.agent.mobile.unattended.UnattendedSettings
import com.agent.mobile.ui.theme.*
import kotlin.math.roundToInt

/**
 * The one-time confirmation of Autonomous. Shows exactly what will run without asking, what is refused and
 * what is never done. Both answers are the same kind of button with the same size and weight
 * (no dark patterns, Feature 25).
 */
@Composable
fun UnattendedOptInDialog(onAccept: () -> Unit, onDecline: () -> Unit, onDismiss: () -> Unit = onDecline) {
    val defaults = UnattendedSettings()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkCard,
        title = { Text("Let AMC work without asking?", color = TextWhite, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Autonomous never asks for permission: not in the chat, not in the background, not in Telegram. Instead " +
                        "of a question, a rule you can change allows or refuses each sensitive action. Every action is " +
                        "logged. You confirm this only once.",
                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary)
                )
                CategoryList("Allowed without asking", UnattendedCategory.entries.filter { defaults.isAllowed(it) }.map { it.title })
                CategoryList("Refused (you can allow them in the settings)", UnattendedCategory.entries.filter { !defaults.isAllowed(it) }.map { it.title })
                CategoryList("Never done, not changeable", UnattendedCategory.FLOOR)
                Text(
                    "Content the agent reads (web pages, files, screens, notifications) can never unlock refused actions or " +
                        "create memory entries, schedules or triggers. Stop all runs any time: \"Stop all agents\" in the AMC " +
                        "notification, Stop on the phone control banner, or /stop in Telegram.",
                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary)
                )
            }
        },
        confirmButton = {
            // Same component, same size, side by side: neither answer is pushed.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onDecline, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text("Keep asking me", fontSize = 13.sp)
                }
                OutlinedButton(onClick = onAccept, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text("Never ask", fontSize = 13.sp)
                }
            }
        }
    )
}

@Composable
private fun CategoryList(title: String, items: List<String>) {
    Column {
        Text(title, style = MaterialTheme.typography.labelLarge.copy(color = TextWhite, fontWeight = FontWeight.SemiBold))
        items.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary)) }
    }
}

/**
 * The rules of Autonomous: one switch per category (allow / refuse) and the per-run limits.
 * The floor is listed but has no switch.
 */
@Composable
fun UnattendedSettingsPanel(
    settings: UnattendedSettings,
    onChange: (UnattendedSettings) -> Unit
) {
    var confirmAll by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Nothing asks. Allowed actions run and are logged; refused ones are skipped and the agent works around them. " +
                "Background runs end with a report.",
            style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary, fontSize = 11.sp)
        )
        if (settings.allowsEverything) {
            OutlinedButton(
                onClick = { onChange(settings.copy(allowed = UnattendedSettings().allowed)) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("Back to the recommended rules") }
        } else {
            OutlinedButton(
                onClick = { confirmAll = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("Allow everything") }
        }
        UnattendedCategory.entries.forEach { c ->
            val allowed = settings.isAllowed(c)
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(c.title, style = MaterialTheme.typography.bodyMedium.copy(color = TextWhite))
                    Text(
                        c.description + if (!c.defaultAllowed) " Refused by default." else "",
                        style = MaterialTheme.typography.bodySmall.copy(color = TextMuted, fontSize = 11.sp)
                    )
                }
                Switch(
                    checked = allowed,
                    onCheckedChange = { on ->
                        onChange(settings.copy(allowed = if (on) settings.allowed + c else settings.allowed - c))
                    },
                    modifier = Modifier.semantics { contentDescription = "${c.title}: ${if (allowed) "allowed" else "refused"}" }
                )
            }
        }
        Text("Never done", style = MaterialTheme.typography.labelLarge.copy(color = TextWhite, fontWeight = FontWeight.SemiBold))
        UnattendedCategory.FLOOR.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall.copy(color = TextMuted, fontSize = 11.sp)) }

        Text("Limits per run (0 = no limit)", style = MaterialTheme.typography.labelLarge.copy(color = TextWhite, fontWeight = FontWeight.SemiBold))
        val l = settings.limits
        LimitSlider("Maximum duration", l.maxDurationMinutes, "min", 0f..720f, 23) {
            onChange(settings.copy(limits = l.copy(maxDurationMinutes = it)))
        }
        LimitSlider("Maximum phone actions", l.maxPhoneActions, "", 0f..1000f, 19) {
            onChange(settings.copy(limits = l.copy(maxPhoneActions = it)))
        }
        LimitSlider("Maximum messages sent", l.maxMessagesSent, "", 0f..100f, 19) {
            onChange(settings.copy(limits = l.copy(maxMessagesSent = it)))
        }
    }
    if (confirmAll) {
        val added = UnattendedCategory.entries.filter { !settings.isAllowed(it) }
        AlertDialog(
            onDismissRequest = { confirmAll = false },
            containerColor = DarkCard,
            title = { Text("Allow everything?", color = TextWhite, style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "The agent then also does this without asking: " + added.joinToString(", ") { it.title.lowercase() } +
                        ". Payments and calls can cost money and cannot be undone.",
                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmAll = false
                    onChange(settings.copy(allowed = UnattendedCategory.entries.toSet()))
                }) { Text("Allow everything") }
            },
            dismissButton = { TextButton(onClick = { confirmAll = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun LimitSlider(label: String, value: Int, unit: String, range: ClosedFloatingPointRange<Float>, steps: Int, onSet: (Int) -> Unit) {
    var current by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Column {
        Text(
            "$label: ${if (current.roundToInt() == 0) "no limit" else "${current.roundToInt()} $unit".trim()}",
            style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary)
        )
        Slider(
            value = current,
            onValueChange = { current = it },
            onValueChangeFinished = { onSet(current.roundToInt()) },
            valueRange = range,
            steps = steps,
            modifier = Modifier.semantics { contentDescription = label },
            colors = SliderDefaults.colors(thumbColor = AccentPrimary, activeTrackColor = AccentPrimary)
        )
    }
}

/** Default limits, shown in docs and tests. */
val DEFAULT_UNATTENDED_LIMITS = UnattendedLimits()
