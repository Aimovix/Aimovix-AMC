package com.agent.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import com.agent.mobile.agent.AutonomousAgentEngine
import com.agent.mobile.data.network.TermuxBridgeClient
import com.agent.mobile.data.storage.PreferenceManager
import com.agent.mobile.service.AgentForegroundService
import com.agent.mobile.data.repository.ChatRepository
import com.agent.mobile.data.storage.db.AppDatabase
import com.agent.mobile.ui.chat.ChatScreen
import com.agent.mobile.ui.settings.SettingsScreen
import com.agent.mobile.ui.setup.SetupWizardScreen
import com.agent.mobile.ui.tutorial.OnboardingTutorialOverlay
import com.agent.mobile.ui.theme.*
import com.agent.mobile.ui.legal.LegalConsentScreen
import com.agent.mobile.ui.legal.LegalTexts


/** The selected bottom tab. Saveable, so rotation or a theme change does not jump back to the chat (#35). */
@Composable
internal fun rememberSelectedTab(initial: Int = 0): MutableIntState = rememberSaveable { mutableIntStateOf(initial) }

/**
 * Keeps each tab's saveable state (typed text, scroll position, handled requests) while another tab
 * is shown. Without it, coming back to the chat lost the draft and repeated the "New task" shortcut.
 */
@Composable
internal fun KeepTabState(tab: Int, content: @Composable () -> Unit) {
    rememberSaveableStateHolder().SaveableStateProvider(tab, content)
}

class MainViewModel : androidx.lifecycle.ViewModel() {
    lateinit var bridgeClient: TermuxBridgeClient
    lateinit var agentEngine: AutonomousAgentEngine
    lateinit var preferenceManager: PreferenceManager
    lateinit var database: AppDatabase
    lateinit var chatRepository: ChatRepository
    var isInitialized = false
        private set

    /** Text/image shared to AMC from another app, waiting to fill the chat input (Teil E, E2). */
    val pendingDraft = kotlinx.coroutines.flow.MutableStateFlow<com.agent.mobile.entry.ChatDraft?>(null)

    /** Increases for every outside request to show the chat (share or "New task" shortcut). */
    val openChatRequests = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /** Increases for every "New task" shortcut: the chat starts a fresh session. */
    val newTaskRequests = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /** Handles an intent relayed by the share target or a launcher shortcut. */
    fun handleEntry(intent: android.content.Intent?) {
        val draft = com.agent.mobile.entry.EntryIntents.draftFromRelay(intent)
        val newTask = intent?.getBooleanExtra(com.agent.mobile.entry.EntryIntents.EXTRA_NEW_TASK, false) == true
        if (draft == null && !newTask) return
        if (newTask) newTaskRequests.value += 1
        if (draft != null) pendingDraft.value = draft
        openChatRequests.value += 1
    }

    fun init(context: android.content.Context) {
        if (isInitialized) return
        val runtime = AgentRuntime.get(context)
        preferenceManager = runtime.preferenceManager
        database = runtime.database
        chatRepository = runtime.chatRepository
        val savedToken = preferenceManager.loadAuthToken()
        bridgeClient = TermuxBridgeClient.getInstance(context, savedToken)
        agentEngine = AutonomousAgentEngine(
            bridgeClient = bridgeClient,
            preferenceManager = preferenceManager,
            chatRepository = chatRepository,
            memoryStore = runtime.memoryStore,
            platform = runtime.platform,
            personaStore = runtime.personaStore,
            phone = runtime.phoneController
        )
        // Chat runs survive the app being closed or killed (#7): checkpoint them, continue stale ones.
        agentEngine.runCheckpointer = runtime.runCheckpointer
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                runtime.runCheckpointer.resumeInterrupted(com.agent.mobile.agent.RunRegistry.active.value.map { it.runId }.toSet())
            } catch (e: Exception) {
                android.util.Log.w("MainViewModel", "Could not continue interrupted runs: ${e.message}")
            }
        }
        // A finished local model setup changes the model; also continue a setup that stopped half-way.
        viewModelScope.launch {
            com.agent.mobile.service.scheduler.LocalModelSetupWorker.activated.collect { agentEngine.reloadSettings() }
        }
        com.agent.mobile.service.scheduler.LocalModelSetupWorker.resumeIfUnfinished(context)
        agentEngine.bridgeRecovery = {
            runtime.bridgeStarter.ensureConnected(bridgeClient, preferenceManager.loadAuthToken(), 20_000L)
        }
        bridgeClient.connect(savedToken)
        // When the bridge is down, let AMC start it in Termux (if allowed) and reconnect at once.
        viewModelScope.launch {
            bridgeClient.connectionStatus.collect { status ->
                if (status is com.agent.mobile.data.model.ConnectionStatus.Error ||
                    status is com.agent.mobile.data.model.ConnectionStatus.Disconnected
                ) {
                    if (preferenceManager.loadAuthToken().isNotBlank() && runtime.bridgeStarter.kick(bridgeClient)) {
                        kotlinx.coroutines.delay(1_500L)
                        bridgeClient.reconnectIfDisconnected(force = true)
                    }
                }
            }
        }
        // Audit retention (30/90/365 days, bounded size) and the optional daily summary.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                runtime.chatRepository.auditLogger.rotate(preferenceManager.loadAuditRetentionDays())
            } catch (e: Exception) {
                android.util.Log.w("MainViewModel", "Audit retention failed: ${e.message}")
            }
        }
        if (preferenceManager.loadDailyReport()) runtime.scheduler.scheduleDailyReport() else runtime.scheduler.cancelDailyReport()
        // Re-arm the heartbeat after app updates or reinstalls.
        if (preferenceManager.loadHeartbeatEnabled()) {
            runtime.scheduler.scheduleHeartbeat(preferenceManager.loadHeartbeatIntervalMinutes())
        }
        // Keep the Telegram channel running (e.g. after an app update).
        if (preferenceManager.loadTelegramEnabled() &&
            preferenceManager.loadAcceptedLegalVersion() >= LegalTexts.VERSION
        ) {
            com.agent.mobile.channel.ChannelGatewayService.start(context)
        }
        isInitialized = true
    }

    override fun onCleared() {
        super.onCleared()
        if (::agentEngine.isInitialized) {
            // A running chat task continues in the background instead of being lost (#7).
            agentEngine.handOffAndClose()
        }
        // Note: bridgeClient is decoupled from ViewModel/Activity lifecycle so that
        // background operations and AgentForegroundService maintain bridge persistence.
    }
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java]
    }

    private val bridgeClient: TermuxBridgeClient get() = viewModel.bridgeClient
    private val agentEngine: AutonomousAgentEngine get() = viewModel.agentEngine
    private val preferenceManager: PreferenceManager get() = viewModel.preferenceManager
    private val database: AppDatabase get() = viewModel.database
    private val chatRepository: ChatRepository get() = viewModel.chatRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Read preferences & database via ViewModel
        try {
            viewModel.init(this)
        } catch (error: IllegalStateException) {
            setContent {
                AutonomousAgentTheme {
                    Surface(modifier = Modifier.fillMaxSize(), color = DarkBackground) {
                        Column(modifier = Modifier.padding(24.dp)) {
                            Text("Secure storage unavailable", style = MaterialTheme.typography.titleLarge)
                            Text("Unlock your device and reopen AMC. Credentials cannot be loaded or saved until encrypted storage is available.")
                            Button(onClick = { recreate() }) { Text("Retry") }
                        }
                    }
                }
            }
            return
        }

        val savedToken = preferenceManager.loadAuthToken()
        // A share or shortcut that started the app (not again after rotation).
        if (savedInstanceState == null) viewModel.handleEntry(intent)

        val legalAlreadyAccepted = preferenceManager.loadAcceptedLegalVersion() >= LegalTexts.VERSION
        // Start the foreground service and ask for permissions only after the user accepted the terms.
        if (legalAlreadyAccepted) {
            requestNotificationPermission()
            AgentForegroundService.start(this)
        }

        setContent {
            AutonomousAgentTheme {
                var legalAccepted by remember { mutableStateOf(legalAlreadyAccepted) }
                if (!legalAccepted) {
                    LegalConsentScreen(
                        onAccept = {
                            preferenceManager.saveAcceptedLegalVersion(LegalTexts.VERSION)
                            legalAccepted = true
                            requestNotificationPermission()
                            AgentForegroundService.start(this@MainActivity)
                        },
                        onDecline = { finish() }
                    )
                } else {
                var selectedTab by rememberSelectedTab()
                // Not saveable on purpose: the token must not end up in the saved instance state.
                var currentToken by remember { mutableStateOf(savedToken) }
                var showTutorial by rememberSaveable {
                    mutableStateOf(!preferenceManager.hasCompletedTutorial())
                }
                val openChatRequests by viewModel.openChatRequests.collectAsState()
                // Handled requests are saved, so a rotation does not jump back to the chat.
                var handledOpenChat by rememberSaveable { mutableStateOf(0L) }
                LaunchedEffect(openChatRequests) {
                    if (openChatRequests > handledOpenChat) {
                        handledOpenChat = openChatRequests
                        selectedTab = 0
                    }
                }
                val pendingDraft by viewModel.pendingDraft.collectAsState()
                val newTaskRequests by viewModel.newTaskRequests.collectAsState()

                Box(modifier = Modifier.fillMaxSize()) {
                    Scaffold(
                        modifier = Modifier.fillMaxSize(),
                        containerColor = DarkBackground,
                        bottomBar = {
                            Column {
                                HorizontalDivider(color = BorderSubtle, thickness = 1.dp)
                                NavigationBar(
                                    containerColor = DarkSurface,
                                    tonalElevation = 0.dp
                                ) {
                                    NavigationBarItem(
                                        selected = selectedTab == 0,
                                        onClick = { selectedTab = 0 },
                                        icon = { Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Chat") },
                                        label = {
                                            Text(
                                                text = "Chat",
                                                fontSize = 10.5.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                                fontWeight = if (selectedTab == 0) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal
                                            )
                                        },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = AccentPrimary,
                                            selectedTextColor = AccentPrimary,
                                            indicatorColor = AccentPrimary.copy(alpha = 0.12f),
                                            unselectedIconColor = TextMuted,
                                            unselectedTextColor = TextMuted
                                        )
                                    )
                                    NavigationBarItem(
                                        selected = selectedTab == 1,
                                        onClick = { selectedTab = 1 },
                                        icon = { Icon(Icons.Default.Terminal, contentDescription = "Terminal") },
                                        label = {
                                            Text(
                                                text = "Terminal",
                                                fontSize = 10.5.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                                fontWeight = if (selectedTab == 1) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal
                                            )
                                        },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = AccentPrimary,
                                            selectedTextColor = AccentPrimary,
                                            indicatorColor = AccentPrimary.copy(alpha = 0.12f),
                                            unselectedIconColor = TextMuted,
                                            unselectedTextColor = TextMuted
                                        )
                                    )
                                    NavigationBarItem(
                                        selected = selectedTab == 2,
                                        onClick = { selectedTab = 2 },
                                        icon = { Icon(Icons.Default.Build, contentDescription = "Setup") },
                                        label = {
                                            Text(
                                                text = "Setup",
                                                fontSize = 10.5.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                                fontWeight = if (selectedTab == 2) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal
                                            )
                                        },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = AccentPrimary,
                                            selectedTextColor = AccentPrimary,
                                            indicatorColor = AccentPrimary.copy(alpha = 0.12f),
                                            unselectedIconColor = TextMuted,
                                            unselectedTextColor = TextMuted
                                        )
                                    )
                                    NavigationBarItem(
                                        selected = selectedTab == 3,
                                        onClick = { selectedTab = 3 },
                                        icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                                        label = {
                                            Text(
                                                text = "Settings",
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                                fontWeight = if (selectedTab == 3) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal
                                            )
                                        },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = AccentPrimary,
                                            selectedTextColor = AccentPrimary,
                                            indicatorColor = AccentPrimary.copy(alpha = 0.12f),
                                            unselectedIconColor = TextMuted,
                                            unselectedTextColor = TextMuted
                                        )
                                    )
                                }
                            }
                        }
                    ) { innerPadding ->
                        Surface(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding),
                            color = DarkBackground
                        ) {
                            KeepTabState(selectedTab) { when (selectedTab) {
                                0 -> ChatScreen(
                                    agentEngine = agentEngine,
                                    bridgeClient = bridgeClient,
                                    onNavigateSetup = { selectedTab = 2 },
                                    onNavigateSettings = { selectedTab = 3 },
                                    draft = pendingDraft,
                                    onDraftConsumed = { viewModel.pendingDraft.value = null },
                                    newTaskRequest = newTaskRequests
                                )
                                1 -> com.agent.mobile.ui.terminal.TerminalScreen(
                                    bridgeClient = bridgeClient
                                )
                                2 -> SetupWizardScreen(
                                    bridgeClient = bridgeClient,
                                    savedToken = currentToken,
                                    onNavigateChat = { selectedTab = 0 },
                                    onTokenChanged = { newToken ->
                                        currentToken = newToken
                                        preferenceManager.saveAuthToken(newToken)
                                        bridgeClient.connect(newToken)
                                    },
                                    aiModelStep = { openUrl ->
                                        val modelConfig by agentEngine.modelConfig.collectAsState()
                                        val providerCheck = remember { com.agent.mobile.data.network.ProviderCheck() }
                                        com.agent.mobile.ui.setup.AiModelCard(
                                            config = modelConfig,
                                            loadProfile = { preferenceManager.loadProviderProfile(it) },
                                            onSave = { agentEngine.setModelConfig(it) },
                                            check = { providerCheck.check(it) },
                                            onOpenUrl = openUrl,
                                            onOpenSettings = { selectedTab = 3 }
                                        )
                                    }
                                )
                                3 -> SettingsScreen(
                                    agentEngine = agentEngine,
                                    preferenceManager = preferenceManager,
                                    chatRepository = chatRepository,
                                    bridgeClient = bridgeClient,
                                    onOpenTutorial = { showTutorial = true }
                                )
                            } }
                        }
                    }

                    // Once, in the chat: Autonomous stops asking only after the user agreed to it.
                    if (!showTutorial && selectedTab == 0) {
                        com.agent.mobile.ui.settings.components.AutonomyConfirmation(agentEngine)
                    }

                    if (showTutorial) {
                        OnboardingTutorialOverlay(
                            onDismiss = {
                                preferenceManager.setTutorialCompleted(true)
                                showTutorial = false
                            },
                            onNavigateToSetup = {
                                preferenceManager.setTutorialCompleted(true)
                                showTutorial = false
                                selectedTab = 2
                            },
                            onNavigateToChat = {
                                preferenceManager.setTutorialCompleted(true)
                                showTutorial = false
                                selectedTab = 0
                            }
                        )
                    }
                }
                }
            }
        }
    }

    /** Android 13+: needed for results and approval requests of background runs. */
    private fun requestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (viewModel.isInitialized) viewModel.handleEntry(intent)
    }

    override fun onStart() {
        super.onStart()
    }

    override fun onResume() {
        super.onResume()
        // Automatically reconnect if disconnected without sending redundant forced pings
        if (viewModel.isInitialized) bridgeClient.reconnectIfDisconnected(force = false)
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}

