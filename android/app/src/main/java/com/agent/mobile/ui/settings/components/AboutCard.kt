package com.agent.mobile.ui.settings.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.agent.mobile.data.network.UpdateCheck
import com.agent.mobile.ui.theme.*
import kotlinx.coroutines.launch

/** Version, update check on request, and the way to report a problem. */
@Composable
fun AboutCard(version: String, check: suspend (String) -> UpdateCheck.Result, onOpenUrl: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<UpdateCheck.Result?>(null) }

    Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = DarkCard, border = BorderStroke(1.dp, BorderSubtle)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("About AMC", style = MaterialTheme.typography.titleMedium)
            Text(
                text = when (val r = result) {
                    null -> if (checking) "Asking GitHub…" else "Version $version"
                    is UpdateCheck.Result.UpToDate -> "Version ${r.version} is the latest."
                    is UpdateCheck.Result.Available -> "Version ${r.version} is available. You have $version."
                    is UpdateCheck.Result.Failed -> r.message
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (result is UpdateCheck.Result.Available) AccentPrimary else TextSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (result is UpdateCheck.Result.Available) {
                    CardAction("Download", Modifier.weight(1f)) { onOpenUrl(UpdateCheck.RELEASE_URL) }
                } else {
                    CardAction("Check for updates", Modifier.weight(1f), enabled = !checking) {
                        checking = true
                        result = null
                        scope.launch {
                            try {
                                result = check(version)
                            } finally {
                                checking = false
                            }
                        }
                    }
                }
                CardAction("Report a problem", Modifier.weight(1f)) {
                    onOpenUrl(UpdateCheck.reportUrl(version, android.os.Build.VERSION.RELEASE))
                }
            }
        }
    }
}
