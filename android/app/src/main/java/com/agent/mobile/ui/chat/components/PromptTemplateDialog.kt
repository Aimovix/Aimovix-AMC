package com.agent.mobile.ui.chat.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agent.mobile.data.model.PromptTemplate
import com.agent.mobile.ui.theme.*

/** Creates or changes a saved prompt. [onDelete] is offered for one that already exists. */
@Composable
fun PromptTemplateDialog(
    initial: PromptTemplate,
    takenNames: List<String>,
    onSave: (PromptTemplate) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(initial.name) }
    var prompt by remember { mutableStateOf(initial.prompt) }
    val taken = takenNames.any { it.equals(name.trim(), ignoreCase = true) }
    val valid = name.isNotBlank() && prompt.isNotBlank() && !taken
    val colors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = AccentPrimary,
        unfocusedBorderColor = BorderSubtle,
        focusedTextColor = TextWhite,
        unfocusedTextColor = TextWhite
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkCard,
        title = {
            Text(if (onDelete == null) "New prompt" else "Edit prompt", style = MaterialTheme.typography.titleMedium, color = TextWhite)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(PromptTemplate.MAX_NAME_CHARS) },
                    label = { Text("Name") },
                    singleLine = true,
                    isError = taken,
                    supportingText = if (taken) ({ Text("This name is already used.") }) else null,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    colors = colors
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it.take(PromptTemplate.MAX_PROMPT_CHARS) },
                    label = { Text("Prompt") },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    colors = colors
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(PromptTemplate(name.trim(), prompt.trim())) }, enabled = valid) {
                Text("Save", style = MaterialTheme.typography.labelLarge, color = if (valid) AccentPrimary else TextMuted)
            }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) { Text("Delete", style = MaterialTheme.typography.labelLarge, color = RedText) }
                }
                TextButton(onClick = onDismiss) { Text("Cancel", style = MaterialTheme.typography.labelLarge, color = TextMuted) }
            }
        }
    )
}
