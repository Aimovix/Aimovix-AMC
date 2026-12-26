package com.agent.mobile.ui.settings.components

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.agent.mobile.data.storage.SettingsBackup
import com.agent.mobile.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Save the settings to a file and read them back, for a new phone or a reinstall. */
@Composable
fun BackupCard(backup: SettingsBackup, onRestored: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf<SettingsBackup.Content?>(null) }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            val saved = withContext(Dispatchers.IO) { writeText(context, uri, backup.export()) }
            toast(if (saved) "Settings saved." else "The file could not be written.")
        }
    }
    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val content = withContext(Dispatchers.IO) { readText(context, uri)?.let { SettingsBackup.parse(it) } }
            if (content == null) toast("This is not an AMC settings file.") else found = content
        }
    }
    fun launch(action: () -> Unit) = try {
        action()
    } catch (e: android.content.ActivityNotFoundException) {
        toast("No app for files on this device.")
    }

    Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = DarkCard, border = BorderStroke(1.dp, BorderSubtle)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Backup", style = MaterialTheme.typography.titleMedium)
            Text(
                "Saves models, limits, prompts, personality, memory and blocked commands to a file. API keys, tokens and " +
                    "permissions are not included. The file is not encrypted.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CardAction("Save to file", Modifier.weight(1f)) { launch { saveLauncher.launch(SettingsBackup.FILE_NAME) } }
                CardAction("Restore", Modifier.weight(1f)) { launch { openLauncher.launch(arrayOf("*/*")) } }
            }
        }
    }

    found?.let { content ->
        RestoreDialog(
            content = content,
            onRestore = {
                found = null
                scope.launch {
                    withContext(Dispatchers.IO) { backup.restore(content) }
                    onRestored()
                    toast("Settings restored.")
                }
            },
            onDismiss = { found = null }
        )
    }
}

/** Shows what is in the file before anything is replaced. */
@Composable
internal fun RestoreDialog(content: SettingsBackup.Content, onRestore: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkCard,
        title = { Text("Restore these settings?", style = MaterialTheme.typography.titleMedium, color = TextWhite) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                content.summary().forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, color = TextWhite) }
                Text(
                    "This replaces your current values. Only use files you saved yourself: the agent follows the " +
                        "personality, memory and checklist in them. API keys and security settings do not change.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onRestore) { Text("Restore", style = MaterialTheme.typography.labelLarge, color = AccentPrimary) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", style = MaterialTheme.typography.labelLarge, color = TextMuted) }
        }
    )
}

@Composable
internal fun CardAction(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, BorderLight),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextWhite)
    ) { Text(label, style = MaterialTheme.typography.labelLarge) }
}

private fun writeText(context: Context, uri: Uri, text: String): Boolean = try {
    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } != null
} catch (e: IOException) {
    false
} catch (e: SecurityException) {
    false
}

private fun readText(context: Context, uri: Uri): String? = try {
    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
        val buffer = CharArray(16 * 1024)
        val out = StringBuilder()
        while (out.length <= SettingsBackup.MAX_FILE_CHARS) {
            val n = reader.read(buffer)
            if (n < 0) break
            out.append(buffer, 0, n)
        }
        out.toString()
    }
} catch (e: IOException) {
    null
} catch (e: SecurityException) {
    null
}
