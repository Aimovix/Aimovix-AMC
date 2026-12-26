package com.agent.mobile.ui.setup

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.agent.mobile.data.model.ModelConfig
import com.agent.mobile.data.model.ProviderType
import com.agent.mobile.data.network.ProviderCheck
import com.agent.mobile.data.network.ProviderKeys
import com.agent.mobile.data.storage.PreferenceManager
import com.agent.mobile.ui.theme.*
import kotlinx.coroutines.launch

/** One line about a provider that helps somebody without an account to choose. */
internal fun providerHint(provider: ProviderType): String = when (provider) {
    ProviderType.GEMINI -> "Good first choice: a Google account is enough, and there is a free tier."
    ProviderType.OPENAI -> "Needs an OpenAI account with prepaid credit. A ChatGPT subscription does not include it."
    ProviderType.CLAUDE -> "Needs a Claude Platform account with prepaid credit. A Claude subscription does not include it."
    ProviderType.GROQ -> "Very fast open models, with a free tier."
    ProviderType.OPENROUTER -> "One key for models of many providers, paid with prepaid credit."
    ProviderType.LOCAL -> "Runs on this phone, offline and without a key. Set up Termux below, then download a model in Settings."
}

/** Results after which the entered key is kept: everything except a key that is missing or refused. */
internal fun shouldSave(outcome: ProviderCheck.Outcome): Boolean = outcome !in setOf(
    ProviderCheck.Outcome.NO_KEY, ProviderCheck.Outcome.OTHER_PROVIDER, ProviderCheck.Outcome.WRONG_KEY
)

/**
 * First setup step: choose who runs the AI model, get a key on the provider's page, paste it, test it.
 * Collapses to one line once a key is stored. The key is saved only after the provider did not refuse it.
 */
@Composable
fun AiModelCard(
    config: ModelConfig,
    loadProfile: (ProviderType) -> PreferenceManager.ProviderProfile,
    onSave: (ModelConfig) -> Unit,
    check: suspend (ModelConfig) -> ProviderCheck.Result,
    onOpenUrl: (String) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val configured = !ProviderKeys.isMissing(config.provider, config.apiKey)

    var expanded by remember { mutableStateOf(!configured) }
    var provider by remember { mutableStateOf(config.provider) }
    // Not saveable on purpose: a key must not end up in the saved instance state.
    var key by remember { mutableStateOf(config.apiKey) }
    var keyVisible by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ProviderCheck.Result?>(null) }
    var note by remember { mutableStateOf<String?>(null) }

    fun enterKey(raw: String) {
        key = ProviderKeys.clean(raw)
        result = null
        note = null
        val owner = ProviderKeys.detect(key)
        if (owner != null && owner != provider) {
            provider = owner
            note = "Recognised a key for ${owner.displayName}."
        }
    }

    fun test(target: ModelConfig) {
        if (testing) return
        testing = true
        result = null
        focusManager.clearFocus()
        scope.launch {
            try {
                val outcome = check(target)
                if (shouldSave(outcome.outcome)) onSave(target)
                result = outcome
                if (outcome.ok) expanded = false
            } finally {
                testing = false
            }
        }
    }

    /** The configuration this card would store: the chosen provider with its known address and model. */
    fun edited(model: String? = null): ModelConfig {
        val profile = if (provider == config.provider) null else loadProfile(provider)
        val sameFallback = config.fallbackProvider == provider
        return config.copy(
            provider = provider,
            modelName = model ?: profile?.modelName ?: config.modelName.ifBlank { provider.defaultModel },
            apiKey = key,
            baseUrl = profile?.baseUrl ?: config.baseUrl.ifBlank { provider.defaultBaseUrl },
            fallbackProvider = if (sameFallback) null else config.fallbackProvider,
            fallbackModelName = if (sameFallback) "" else config.fallbackModelName,
            fallbackApiKey = if (sameFallback) "" else config.fallbackApiKey,
            fallbackBaseUrl = if (sameFallback) "" else config.fallbackBaseUrl
        )
    }

    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = DarkCard) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "AI model", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = if (configured) "${config.provider.displayName} · ${config.modelName}" else "Needed first: the agent thinks with it",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                if (configured && !expanded) {
                    TextButton(onClick = { test(config) }, enabled = !testing) {
                        Text("Test", style = MaterialTheme.typography.labelLarge, color = AccentPrimary)
                    }
                }
                if (configured) {
                    TextButton(onClick = {
                        if (!expanded) {
                            provider = config.provider
                            key = config.apiKey
                            result = null
                            note = null
                        }
                        expanded = !expanded
                    }) {
                        Text(if (expanded) "Close" else "Change", style = MaterialTheme.typography.labelLarge, color = AccentPrimary)
                    }
                }
            }

            AnimatedVisibility(visible = expanded, enter = amcEnter(), exit = amcExit()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ProviderChips(selected = provider) { chosen ->
                        if (chosen != provider) {
                            provider = chosen
                            key = if (chosen == config.provider) config.apiKey else loadProfile(chosen).apiKey
                            result = null
                            note = null
                        }
                    }
                    Text(text = providerHint(provider), style = MaterialTheme.typography.bodySmall, color = TextSecondary)

                    if (provider == ProviderType.LOCAL) {
                        SecondaryAction("Open settings", onOpenSettings)
                    } else {
                        ProviderKeys.keyPageUrl(provider)?.let { url ->
                            SecondaryAction("Get a key from ${provider.displayName}") { onOpenUrl(url) }
                        }
                        OutlinedTextField(
                            value = key,
                            onValueChange = { enterKey(it) },
                            label = { Text("API key") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = MaterialTheme.shapes.small,
                            textStyle = CodeStyle.copy(color = TextWhite),
                            visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { if (key.isNotBlank()) test(edited()) }),
                            trailingIcon = {
                                Row {
                                    IconButton(onClick = { keyVisible = !keyVisible }) {
                                        Icon(
                                            if (keyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = if (keyVisible) "Hide key" else "Show key",
                                            tint = TextMuted
                                        )
                                    }
                                    IconButton(onClick = {
                                        val clip = clipboardText(context)
                                        if (clip.isBlank()) note = "The clipboard is empty. Copy the key first." else enterKey(clip)
                                    }) {
                                        Icon(Icons.Default.ContentPaste, contentDescription = "Paste key", tint = AccentPrimary)
                                    }
                                }
                            },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = AccentPrimary,
                                unfocusedBorderColor = BorderSubtle,
                                focusedTextColor = TextWhite,
                                unfocusedTextColor = TextWhite,
                                focusedContainerColor = DarkSurface,
                                unfocusedContainerColor = DarkSurface
                            )
                        )
                        note?.let { Text(text = it, style = MaterialTheme.typography.bodySmall, color = TextSecondary) }
                        Button(
                            onClick = { test(edited()) },
                            enabled = key.isNotBlank() && !testing,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.medium,
                            colors = ButtonDefaults.buttonColors(containerColor = AccentPrimary, contentColor = Color.Black)
                        ) {
                            Text(if (testing) "Testing…" else "Save and test", style = MaterialTheme.typography.labelLarge)
                        }
                        Text(
                            text = "The key is stored encrypted on this phone. The test sends one very short message.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted
                        )
                    }
                }
            }

            ProviderCheckStatus(testing = testing, result = result)
            val failed = result?.takeIf { it.outcome == ProviderCheck.Outcome.UNKNOWN_MODEL || it.outcome == ProviderCheck.Outcome.NO_CREDIT }
            if (failed != null && !testing) {
                ModelChips(models = failed.models.ifEmpty { provider.suggestedModels }, selected = config.modelName) { test(edited(model = it)) }
            }
        }
    }
}

/** Progress or outcome of a connection test, also announced by screen readers. */
@Composable
fun ProviderCheckStatus(testing: Boolean, result: ProviderCheck.Result?, modifier: Modifier = Modifier) {
    if (!testing && result == null) return
    Row(
        modifier = modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (testing || result == null) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = AccentPrimary)
            Spacer(modifier = Modifier.width(10.dp))
            Text("Asking the provider…", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        } else {
            val tone = when {
                result.ok -> StatusOnline
                result.outcome == ProviderCheck.Outcome.WRONG_KEY || result.outcome == ProviderCheck.Outcome.OTHER_PROVIDER -> RedText
                else -> YellowWarning
            }
            Icon(
                if (result.ok) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null, tint = tone, modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(result.message, style = MaterialTheme.typography.bodySmall, color = TextWhite)
        }
    }
}

/** Models to pick from, in one scrolling row. */
@Composable
fun ModelChips(models: List<String>, selected: String, onPick: (String) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        models.take(MAX_MODEL_CHIPS).forEach { model ->
            FilterChip(
                selected = model == selected,
                onClick = { onPick(model) },
                label = { Text(model, style = CodeStyle) },
                colors = amcChipColors()
            )
        }
    }
}

private const val MAX_MODEL_CHIPS = 60

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderChips(selected: ProviderType, onPick: (ProviderType) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ProviderType.entries.forEach { provider ->
            FilterChip(
                selected = provider == selected,
                onClick = { onPick(provider) },
                label = { Text(if (provider == ProviderType.LOCAL) "On this phone" else provider.displayName) },
                colors = amcChipColors()
            )
        }
    }
}

@Composable
private fun amcChipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = AccentPrimary.copy(alpha = 0.15f),
    selectedLabelColor = AccentPrimary,
    containerColor = DarkCardElevated,
    labelColor = TextSecondary
)

@Composable
private fun SecondaryAction(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, BorderLight),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextWhite)
    ) {
        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp), tint = AccentPrimary)
        Spacer(modifier = Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

/** The plain text on the clipboard, or an empty string. */
internal fun clipboardText(context: Context): String {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = clipboard.primaryClip ?: return ""
    return if (clip.itemCount == 0) "" else clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
}
