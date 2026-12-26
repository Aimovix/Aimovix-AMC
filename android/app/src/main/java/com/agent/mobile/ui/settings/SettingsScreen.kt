package com.agent.mobile.ui.settings

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agent.mobile.agent.AutonomousAgentEngine
import com.agent.mobile.data.model.ModelConfig
import com.agent.mobile.data.model.ProviderType
import com.agent.mobile.data.network.ProviderCheck
import com.agent.mobile.data.network.ProviderKeys
import com.agent.mobile.data.network.TermuxBridgeClient
import com.agent.mobile.data.repository.ChatRepository
import com.agent.mobile.data.storage.PreferenceManager
import com.agent.mobile.service.scheduler.SchedulerManager
import com.agent.mobile.ui.settings.components.AutonomyCard
import com.agent.mobile.ui.settings.components.PolicySimulatorCard
import com.agent.mobile.ui.settings.components.CronSyncCard
import com.agent.mobile.ui.settings.components.SecurityCockpitCard
import com.agent.mobile.ui.setup.ProviderCheckStatus
import com.agent.mobile.ui.setup.shouldSave
import com.agent.mobile.ui.theme.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    agentEngine: AutonomousAgentEngine,
    preferenceManager: PreferenceManager,
    chatRepository: ChatRepository? = null,
    bridgeClient: TermuxBridgeClient? = null,
    onOpenTutorial: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val currentConfig by agentEngine.modelConfig.collectAsState()

    var selectedProvider by remember(currentConfig) { mutableStateOf(currentConfig.provider) }
    var apiKey by remember(currentConfig) { mutableStateOf(currentConfig.apiKey) }
    var modelName by remember(currentConfig) { mutableStateOf(currentConfig.modelName) }
    var baseUrl by remember(currentConfig) { mutableStateOf(currentConfig.baseUrl) }

    var fallbackProvider by remember(currentConfig) { mutableStateOf(currentConfig.fallbackProvider) }
    var fallbackModelName by remember(currentConfig) { mutableStateOf(currentConfig.fallbackModelName) }
    var fallbackApiKey by remember(currentConfig) { mutableStateOf(currentConfig.fallbackApiKey) }
    var fallbackBaseUrl by remember(currentConfig) { mutableStateOf(currentConfig.fallbackBaseUrl) }

    var isApiKeyVisible by remember { mutableStateOf(false) }
    var isFallbackApiKeyVisible by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showFallbackSection by remember { mutableStateOf(fallbackProvider != null) }

    // Restoring a backup changes the values behind some cards, so they are built again then.
    var restoreCount by remember { mutableStateOf(0) }

    val scrollState = rememberScrollState()
    val schedulerManager = remember { SchedulerManager(context) }

    val coroutineScope = rememberCoroutineScope()
    val providerCheck = remember { ProviderCheck() }
    var testing by remember { mutableStateOf(false) }
    var checkResult by remember { mutableStateOf<ProviderCheck.Result?>(null) }

    /** Everything entered above as one configuration. */
    fun editedConfig() = ModelConfig(
        provider = selectedProvider,
        modelName = modelName.trim().ifEmpty { selectedProvider.defaultModel },
        apiKey = ProviderKeys.clean(apiKey),
        baseUrl = baseUrl.trim().ifEmpty { selectedProvider.defaultBaseUrl },
        fallbackProvider = if (showFallbackSection) fallbackProvider else null,
        fallbackModelName = if (showFallbackSection) fallbackModelName.trim() else "",
        fallbackApiKey = if (showFallbackSection) ProviderKeys.clean(fallbackApiKey) else "",
        fallbackBaseUrl = if (showFallbackSection) fallbackBaseUrl.trim() else ""
    )

    fun save(config: ModelConfig) {
        agentEngine.setModelConfig(config)
        preferenceManager.saveModelConfig(config)
        config.fallbackProvider?.let { fallback ->
            preferenceManager.saveProviderProfile(
                fallback,
                config.fallbackApiKey,
                config.fallbackBaseUrl.ifEmpty { fallback.defaultBaseUrl },
                config.fallbackModelName.ifEmpty { fallback.defaultModel }
            )
        }
    }

    fun saveAndTest() {
        if (testing) return
        testing = true
        checkResult = null
        focusManager.clearFocus()
        val config = editedConfig()
        coroutineScope.launch {
            try {
                val outcome = providerCheck.check(config)
                if (shouldSave(outcome.outcome)) save(config)
                checkResult = outcome
            } finally {
                testing = false
            }
        }
    }

    val switchPrimaryProvider = { target: ProviderType ->
        if (selectedProvider != target) {
            checkResult = null
            preferenceManager.saveProviderProfile(selectedProvider, apiKey.trim(), baseUrl.trim(), modelName.trim())
            selectedProvider = target
            val profile = preferenceManager.loadProviderProfile(target)
            baseUrl = profile.baseUrl
            modelName = profile.modelName
            apiKey = profile.apiKey
        }
    }

    val switchFallbackProvider = { target: ProviderType ->
        if (fallbackProvider != target) {
            fallbackProvider?.let { curr ->
                preferenceManager.saveProviderProfile(curr, fallbackApiKey.trim(), fallbackBaseUrl.trim(), fallbackModelName.trim())
            }
            fallbackProvider = target
            val profile = preferenceManager.loadProviderProfile(target)
            fallbackBaseUrl = profile.baseUrl
            fallbackModelName = profile.modelName
            fallbackApiKey = profile.apiKey
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = DarkBackground,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = null,
                            tint = AccentPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Settings",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                color = TextWhite
                            )
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkSurface)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Section 1: Provider Selection Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = DarkCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "AI MODEL PROVIDER",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            color = TextMuted,
                            letterSpacing = 1.sp
                        )
                    )

                    ProviderType.entries.forEach { provider ->
                        val isSelected = selectedProvider == provider
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) DarkCardElevated else DarkCard,
                            border = BorderStroke(
                                width = if (isSelected) 1.5.dp else 1.dp,
                                color = if (isSelected) AccentPrimary else BorderSubtle
                            ),
                            onClick = { switchPrimaryProvider(provider) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = provider.displayName,
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                color = if (isSelected) TextWhite else TextSecondary
                                            )
                                        )
                                        if (isSelected) {
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Surface(
                                                color = AccentPrimary.copy(alpha = 0.15f),
                                                shape = RoundedCornerShape(4.dp)
                                            ) {
                                                Text(
                                                    text = "ACTIVE",
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        color = AccentPrimary,
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = "Default: ${provider.defaultModel}",
                                        style = MaterialTheme.typography.labelSmall.copy(color = TextMuted, fontSize = 11.sp)
                                    )
                                }

                                RadioButton(
                                    selected = isSelected,
                                    onClick = { switchPrimaryProvider(provider) },
                                    colors = RadioButtonDefaults.colors(
                                        selectedColor = AccentPrimary,
                                        unselectedColor = BorderLight
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // Section 2: Model & Credentials Configuration Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = DarkCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(
                        text = "Configuration • ${selectedProvider.displayName}",
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            color = TextWhite
                        )
                    )

                    // Suggested Model Quick-Select Chips
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (checkResult?.models.isNullOrEmpty()) "Suggested models:" else "Models your key can use:",
                            style = MaterialTheme.typography.labelSmall.copy(color = TextMuted)
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            // After a test: what this key may really use, instead of the built-in list.
                            val offered = checkResult?.models.orEmpty().take(60).ifEmpty { selectedProvider.suggestedModels }
                            offered.forEach { suggestion ->
                                val isChosen = modelName.trim().equals(suggestion, ignoreCase = true)
                                FilterChip(
                                    selected = isChosen,
                                    onClick = { modelName = suggestion },
                                    label = {
                                        Text(
                                            text = suggestion,
                                            fontSize = 12.sp,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = if (isChosen) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = AccentPrimary.copy(alpha = 0.15f),
                                        selectedLabelColor = AccentPrimary,
                                        containerColor = DarkCardElevated,
                                        labelColor = TextSecondary
                                    ),
                                    border = FilterChipDefaults.filterChipBorder(
                                        enabled = true,
                                        selected = isChosen,
                                        borderColor = if (isChosen) AccentPrimary else BorderSubtle,
                                        selectedBorderColor = AccentPrimary,
                                        borderWidth = 1.dp
                                    )
                                )
                            }
                        }
                    }

                    // Model Name Field
                    OutlinedTextField(
                        value = modelName,
                        onValueChange = { modelName = it },
                        label = { Text("Model name") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(8.dp),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, color = TextWhite),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AccentPrimary,
                            unfocusedBorderColor = BorderSubtle,
                            focusedTextColor = TextWhite,
                            unfocusedTextColor = TextWhite,
                            focusedContainerColor = DarkSurface,
                            unfocusedContainerColor = DarkSurface
                        )
                    )

                    // API Key Field
                    if (selectedProvider != ProviderType.LOCAL) {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("API Key") },
                            placeholder = { Text("Paste your API key...") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(8.dp),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, color = TextWhite),
                            visualTransformation = if (isApiKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { isApiKeyVisible = !isApiKeyVisible }) {
                                        Icon(
                                            imageVector = if (isApiKeyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = "Show",
                                            tint = TextMuted
                                        )
                                    }
                                    IconButton(onClick = {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        val clip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: ""
                                        if (clip.isNotEmpty()) {
                                            val cleaned = ProviderKeys.clean(clip)
                                            // A key of another provider switches to that provider.
                                            ProviderKeys.detect(cleaned)?.let { switchPrimaryProvider(it) }
                                            apiKey = cleaned
                                            Toast.makeText(context, "API key pasted", Toast.LENGTH_SHORT).show()
                                        }
                                    }) {
                                        Icon(Icons.Default.ContentPaste, contentDescription = "Paste", tint = AccentPrimary)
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
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProviderKeys.keyPageUrl(selectedProvider)?.let { url ->
                            OutlinedButton(
                                onClick = { openWebPage(context, url) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.medium,
                                border = BorderStroke(1.dp, BorderLight),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextWhite)
                            ) { Text("Get a key", style = MaterialTheme.typography.labelLarge) }
                        }
                        Button(
                            onClick = { saveAndTest() },
                            enabled = !testing,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.medium,
                            colors = ButtonDefaults.buttonColors(containerColor = AccentPrimary, contentColor = Color.Black)
                        ) { Text(if (testing) "Testing…" else "Save and test", style = MaterialTheme.typography.labelLarge) }
                    }
                    ProviderCheckStatus(testing = testing, result = checkResult)

                    // Advanced Base URL Accordion
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = DarkSurface,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, BorderSubtle),
                        onClick = { showAdvanced = !showAdvanced }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Tune, contentDescription = null, tint = TextMuted, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Advanced endpoint settings", style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary))
                            }
                            Icon(if (showAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null, tint = TextMuted)
                        }
                    }

                    AnimatedVisibility(visible = showAdvanced) {
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            label = { Text("Base URL") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(8.dp),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = TextWhite),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = AccentPrimary,
                                unfocusedBorderColor = BorderSubtle,
                                focusedTextColor = TextWhite,
                                unfocusedTextColor = TextWhite,
                                focusedContainerColor = DarkSurface,
                                unfocusedContainerColor = DarkSurface
                            )
                        )
                    }
                }
            }

            // Section 3: Fallback Provider Resilience Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = DarkCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Secondary fallback provider",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold, color = TextWhite)
                            )
                            Text(
                                text = "Switch automatically on rate limits (429), timeouts, or API failures",
                                style = MaterialTheme.typography.bodySmall.copy(color = TextMuted, fontSize = 11.sp)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = showFallbackSection,
                            onCheckedChange = {
                                showFallbackSection = it
                                if (!it) fallbackProvider = null
                                else if (fallbackProvider == null) {
                                    fallbackProvider = if (selectedProvider != ProviderType.GROQ) ProviderType.GROQ else ProviderType.LOCAL
                                    fallbackModelName = fallbackProvider!!.defaultModel
                                    fallbackBaseUrl = fallbackProvider!!.defaultBaseUrl
                                }
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = AccentPrimary)
                        )
                    }

                    AnimatedVisibility(visible = showFallbackSection && fallbackProvider != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Select fallback provider:", style = MaterialTheme.typography.labelSmall.copy(color = TextMuted))
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                ProviderType.entries.filter { it != selectedProvider }.forEach { prov ->
                                    val isChosen = fallbackProvider == prov
                                    FilterChip(
                                        selected = isChosen,
                                        onClick = { switchFallbackProvider(prov) },
                                        label = { Text(prov.displayName, fontSize = 11.sp) },
                                        shape = RoundedCornerShape(8.dp),
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = AccentPrimary.copy(alpha = 0.2f),
                                            selectedLabelColor = AccentPrimary
                                        )
                                    )
                                }
                            }

                            OutlinedTextField(
                                value = fallbackModelName,
                                onValueChange = { fallbackModelName = it },
                                label = { Text("Fallback model") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                shape = RoundedCornerShape(8.dp),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = TextWhite),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = AccentPrimary,
                                    unfocusedBorderColor = BorderSubtle,
                                    focusedTextColor = TextWhite,
                                    unfocusedTextColor = TextWhite,
                                    focusedContainerColor = DarkSurface,
                                    unfocusedContainerColor = DarkSurface
                                )
                            )

                            if (fallbackProvider != ProviderType.LOCAL) {
                                OutlinedTextField(
                                    value = fallbackApiKey,
                                    onValueChange = { fallbackApiKey = it },
                                    label = { Text("Fallback API Key") },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true,
                                    shape = RoundedCornerShape(8.dp),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = TextWhite),
                                    visualTransformation = if (isFallbackApiKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { isFallbackApiKeyVisible = !isFallbackApiKeyVisible }) {
                                            Icon(if (isFallbackApiKeyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = null, tint = TextMuted)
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
                            }
                        }
                    }
                }
            }

            // Section 3b: Autonomy (step budget, heartbeat, memory, scheduled agent tasks)
            key(restoreCount) {
                AutonomyCard(
                    agentEngine = agentEngine,
                    preferenceManager = preferenceManager,
                    memoryStore = agentEngine.memoryStore,
                    schedulerManager = schedulerManager
                )
            }

            // Section 3c: Messaging channels (Telegram remote control)
            val telegramManager = remember {
                try { com.agent.mobile.AgentRuntime.get(context).telegram } catch (e: IllegalStateException) { null }
            }
            if (telegramManager != null) {
                com.agent.mobile.ui.settings.components.ChannelsCard(
                    preferenceManager = preferenceManager,
                    telegram = telegramManager
                )
            }

            // Section 3d: Phone control (screen, notifications, block list, triggers)
            var remotePhoneControl by remember { mutableStateOf(preferenceManager.loadPhoneControlRemote()) }
            com.agent.mobile.ui.settings.components.PhoneControlCard(
                preferenceManager = preferenceManager,
                remoteEnabled = remotePhoneControl,
                onRemoteChange = {
                    remotePhoneControl = it
                    preferenceManager.savePhoneControlRemote(it)
                }
            )

            // Section 4: Security Cockpit & Guardrails
            var autonomousRules by remember(restoreCount) { mutableStateOf(preferenceManager.loadUnattendedSettings()) }
            val securityPreset by agentEngine.securityPreset.collectAsState()
            val autonomyConfirmed by agentEngine.autonomyConfirmed.collectAsState()
            key(restoreCount) {
                SecurityCockpitCard(
                    agentEngine = agentEngine,
                    preferenceManager = preferenceManager,
                    chatRepository = chatRepository,
                    onRulesChange = { autonomousRules = it }
                )
            }

            // Section 4b: try a command against every security mode
            PolicySimulatorCard(
                remoteScreenControl = remotePhoneControl,
                rules = autonomousRules,
                autonomyActive = autonomyConfirmed && securityPreset == com.agent.mobile.data.model.SecurityPreset.AUTONOMOUS
            )

            // Section 4c: local model on the phone (Termux llama.cpp)
            if (bridgeClient != null) {
                com.agent.mobile.ui.settings.components.LocalModelCard(
                    agentEngine = agentEngine,
                    preferenceManager = preferenceManager,
                    bridgeClient = bridgeClient
                )
            }

            // Section 5: Cron-Sync & Hybrid Scheduler
            if (bridgeClient != null) {
                CronSyncCard(
                    bridgeClient = bridgeClient,
                    schedulerManager = schedulerManager
                )
            }

            // Section 5a: settings backup
            val runtime = remember { try { com.agent.mobile.AgentRuntime.get(context) } catch (e: IllegalStateException) { null } }
            if (runtime != null) {
                com.agent.mobile.ui.settings.components.BackupCard(
                    backup = remember { com.agent.mobile.data.storage.SettingsBackup(preferenceManager, runtime.memoryStore, runtime.personaStore) },
                    onRestored = {
                        agentEngine.reloadSettings()
                        if (preferenceManager.loadHeartbeatEnabled()) {
                            schedulerManager.scheduleHeartbeat(preferenceManager.loadHeartbeatIntervalMinutes())
                        }
                        restoreCount++
                    }
                )
            }

            // Section 5b: Legal & privacy
            var showLegal by remember { mutableStateOf(false) }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = DarkCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Legal & privacy",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold, color = TextWhite)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val acceptedAt = preferenceManager.loadAcceptedLegalAt()
                        Text(
                            text = "Terms of use, disclaimer and privacy notice" +
                                if (acceptedAt > 0) " · accepted " + java.text.DateFormat.getDateInstance().format(java.util.Date(acceptedAt)) else "",
                            style = MaterialTheme.typography.bodySmall.copy(color = TextMuted, fontSize = 11.5.sp)
                        )
                    }
                    OutlinedButton(
                        onClick = { showLegal = true },
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, AccentPrimary.copy(alpha = 0.5f)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.Gavel, contentDescription = null, modifier = Modifier.size(16.dp), tint = AccentPrimary)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Read", color = TextWhite, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                    }
                }
            }
            if (showLegal) {
                com.agent.mobile.ui.legal.LegalTextsDialog(onDismiss = { showLegal = false })
            }

            // Section 6: App Walkthrough & Tutorial
            if (onOpenTutorial != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = DarkCard,
                    border = BorderStroke(1.dp, BorderSubtle)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "App Tutorial & Walkthrough",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextWhite
                                )
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Replay the step-by-step setup guide and app tour",
                                style = MaterialTheme.typography.bodySmall.copy(color = TextMuted, fontSize = 11.5.sp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        OutlinedButton(
                            onClick = onOpenTutorial,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, AccentPrimary.copy(alpha = 0.5f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextWhite),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp), tint = AccentPrimary)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Open", fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                        }
                    }
                }
            }

            // Section 6b: version, updates, feedback
            val version = remember {
                try {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
                } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
                    ""
                }
            }
            val updateCheck = remember { com.agent.mobile.data.network.UpdateCheck() }
            com.agent.mobile.ui.settings.components.AboutCard(
                version = version,
                check = { updateCheck.check(it) },
                onOpenUrl = { openWebPage(context, it) }
            )

            // Section 7: Save Button
            Button(
                onClick = {
                    val config = editedConfig()
                    save(config)
                    focusManager.clearFocus()
                    Toast.makeText(context, "Saved: ${config.provider.displayName} (${config.modelName})", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AccentPrimary,
                    contentColor = Color.Black
                )
            ) {
                Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Save all settings",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                )
            }
        }
    }
}

/** Opens [url] in the browser; a phone without one shows the address instead. */
internal fun openWebPage(context: Context, url: String) {
    try {
        context.startActivity(
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (e: android.content.ActivityNotFoundException) {
        Toast.makeText(context, "No browser found. Open $url", Toast.LENGTH_LONG).show()
    }
}
