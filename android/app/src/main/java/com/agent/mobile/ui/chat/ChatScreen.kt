package com.agent.mobile.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.agent.mobile.agent.AutonomousAgentEngine
import com.agent.mobile.data.model.*
import com.agent.mobile.data.network.ProviderKeys
import com.agent.mobile.data.network.TermuxBridgeClient
import com.agent.mobile.entry.TextAttachment
import com.agent.mobile.entry.TextAttachments
import com.agent.mobile.ui.chat.components.AgentProgressPanel
import com.agent.mobile.ui.chat.components.PromptTemplateDialog
import com.agent.mobile.ui.chat.components.ConnectionBanner
import com.agent.mobile.ui.chat.components.MissingKeyBanner
import com.agent.mobile.ui.chat.components.ArtifactViewerDialog
import com.agent.mobile.ui.chat.components.MessageBubble
import com.agent.mobile.entry.ChatDraft
import com.agent.mobile.ui.chat.components.MessageActionsSheet
import com.agent.mobile.ui.chat.components.EmptyStateSuggestions
import com.agent.mobile.ui.chat.components.QuickActionToolbar
import com.agent.mobile.ui.chat.components.RunsInboxDialog
import com.agent.mobile.ui.chat.components.SessionDrawerContent
import com.agent.mobile.ui.chat.components.VoiceInputButton
import com.agent.mobile.data.storage.PreferenceManager
import com.agent.mobile.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    agentEngine: AutonomousAgentEngine,
    bridgeClient: TermuxBridgeClient,
    onNavigateSetup: () -> Unit,
    onNavigateSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** Shared from another app: fills the input (and the image), never sends on its own. */
    draft: ChatDraft? = null,
    onDraftConsumed: () -> Unit = {},
    /** Increases for every "New task" shortcut. */
    newTaskRequest: Long = 0L
) {
    val messages by agentEngine.messages.collectAsState()
    // Tool results are shown inside the message that made the call. As list entries of their own they
    // would only leave gaps.
    val shownMessages = remember(messages) { messages.filter { it.role != MessageRole.TOOL } }
    val toolResults = remember(messages) { messages.mapNotNull { it.toolResult?.takeIf { r -> r.toolCallId.isNotEmpty() } }.associateBy { it.toolCallId } }
    val activeMessageId = remember(messages) { messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.id }
    val isBusy by agentEngine.isBusy.collectAsState()
    val securityPreset by agentEngine.securityPreset.collectAsState()
    var presetMenuExpanded by remember { mutableStateOf(false) }
    val modelConfig by agentEngine.modelConfig.collectAsState()
    val keyMissing = ProviderKeys.isMissing(modelConfig.provider, modelConfig.apiKey)
    val connectionStatus by bridgeClient.connectionStatus.collectAsState()
    val currentSession by agentEngine.currentSession.collectAsState()
    val artifacts by agentEngine.artifacts.collectAsState()
    val metrics by agentEngine.metrics.collectAsState()
    val pendingApproval by agentEngine.pendingApproval.collectAsState()
    val plan by agentEngine.plan.collectAsState()
    val currentStep by agentEngine.currentStep.collectAsState()
    val maxSteps by agentEngine.maxSteps.collectAsState()
    val queuedInputs by agentEngine.queuedInputs.collectAsState()

    // Kept while the user looks at another tab and across rotation (very long drafts only in memory).
    var inputText by rememberSaveable(
        stateSaver = androidx.compose.runtime.saveable.Saver<String, String>(save = { it.take(MAX_SAVED_DRAFT_CHARS) }, restore = { it })
    ) { mutableStateOf("") }
    var textBeforeVoice by remember { mutableStateOf("") }
    var showModelPickerDialog by remember { mutableStateOf(false) }
    var actionMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var showRunsInbox by remember { mutableStateOf(false) }
    val activeRuns by com.agent.mobile.agent.RunRegistry.active.collectAsState()
    val inputFocus = remember { FocusRequester() }
    val haptics = LocalHapticFeedback.current
    var viewingArtifactPath by remember { mutableStateOf<String?>(null) }
    val viewingArtifact = artifacts.firstOrNull { it.path == viewingArtifactPath }

    // Multimodal image attachment states
    var pendingImageBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var pendingImageBase64 by remember { mutableStateOf<String?>(null) }
    var pendingImageMimeType by remember { mutableStateOf<String?>("image/jpeg") }
    var showAttachMenu by remember { mutableStateOf(false) }
    var pendingFile by remember { mutableStateOf<TextAttachment?>(null) }

    // The user's own prompts for the quick action bar.
    val prefs = agentEngine.preferenceManager
    var templates by remember { mutableStateOf(prefs?.loadPromptTemplates().orEmpty()) }
    var editedTemplate by remember { mutableStateOf<PromptTemplate?>(null) }

    val listState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    val context = LocalContext.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val coroutineScope = rememberCoroutineScope()

    // Read aloud (text-to-speech), released with the screen.
    val readAloud = remember { ReadAloud(context) }
    val reading by readAloud.speaking.collectAsState()
    DisposableEffect(readAloud) { onDispose { readAloud.shutdown() } }

    suspend fun attachFile(uri: Uri) {
        when (val outcome = TextAttachments.read(context, uri)) {
            is TextAttachments.Outcome.Read -> {
                pendingFile = outcome.file
                if (outcome.file.truncated) {
                    android.widget.Toast.makeText(context, "Long file: only the first ${TextAttachments.MAX_CHARS} characters are attached.", android.widget.Toast.LENGTH_LONG).show()
                }
            }
            is TextAttachments.Outcome.Failed -> android.widget.Toast.makeText(context, outcome.message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    // A share from another app fills the input; the user decides what to ask and sends it.
    LaunchedEffect(draft) {
        val d = draft ?: return@LaunchedEffect
        if (d.text.isNotBlank()) inputText = if (inputText.isBlank()) d.text else inputText + "\n\n" + d.text
        d.imageUri?.let { uri ->
            processImageUri(context, uri)?.let { res ->
                pendingImageBase64 = res.first
                pendingImageMimeType = res.second
                pendingImageBitmap = res.third
            }
        }
        d.fileUri?.let { attachFile(it) }
        onDraftConsumed()
        runCatching { inputFocus.requestFocus() }
    }
    // "New task" shortcut: a fresh chat with the cursor in the input (once per request, also across rotation).
    var handledNewTask by rememberSaveable { mutableStateOf(0L) }
    LaunchedEffect(newTaskRequest) {
        if (newTaskRequest > handledNewTask) {
            handledNewTask = newTaskRequest
            if (!isBusy) agentEngine.createNewSession()
            runCatching { inputFocus.requestFocus() }
        }
    }

    // Activity result launchers for files, camera and gallery
    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) coroutineScope.launch { attachFile(uri) }
    }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            coroutineScope.launch {
                val res = processImageUri(context, uri)
                if (res != null) {
                    pendingImageBase64 = res.first
                    pendingImageMimeType = res.second
                    pendingImageBitmap = res.third
                }
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap: Bitmap? ->
        if (bitmap != null) {
            coroutineScope.launch {
                val (b64, scaled) = withContext(Dispatchers.IO) {
                    val stream = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, stream)
                    Pair(Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP), bitmap)
                }
                pendingImageBitmap = scaled
                pendingImageBase64 = b64
                pendingImageMimeType = "image/jpeg"
            }
        }
    }

    // Leaving a chat stops its task, so ask first while one is running.
    var leaveAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leaveChat(action: () -> Unit) {
        if (agentEngine.isBusy.value) leaveAction = action else action()
    }
    // A search result to scroll to; a new object per request, handled once.
    var jump by remember { mutableStateOf<MessageJump?>(null) }
    var handledJump by remember { mutableStateOf<MessageJump?>(null) }

    /** Sends the input (keyboard and send button): a task, or an addition to the running one. */
    fun submit() {
        val file = pendingFile
        if (inputText.isBlank() && pendingImageBase64 == null && file == null) return
        val prompt = inputText.trim().ifEmpty {
            when {
                file == null -> "Analyze the attached image."
                pendingImageBase64 == null -> "Read the attached file and summarize it."
                else -> "Look at the attached image and file."
            }
        }
        val imgB64 = pendingImageBase64
        val mime = pendingImageMimeType

        if (prompt.startsWith("/boost", ignoreCase = true) || prompt.startsWith("amc boost", ignoreCase = true)) {
            inputText = ""
            pendingImageBitmap = null
            pendingImageBase64 = null
            focusManager.clearFocus()
            coroutineScope.launch {
                bridgeClient.forceReconnect()
                val connected = bridgeClient.awaitConnected(3000)
                val isIgnoringBattery = TermuxBridgeClient.isIgnoringBatteryOptimizations(context, "com.termux")
                if (connected) {
                    bridgeClient.triggerBoost()
                    android.widget.Toast.makeText(context, "Termux background boost requested.", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    android.widget.Toast.makeText(context, "Connecting to Termux... Leave Termux running in the background.", android.widget.Toast.LENGTH_LONG).show()
                    if (!isIgnoringBattery) {
                        try {
                            context.startActivity(TermuxBridgeClient.getTermuxBatterySettingsIntent())
                        } catch (e: Exception) {
                            // ignore
                        }
                    }
                }
            }
        } else if (keyMissing) {
            // The text stays in the input; it is still there when the user comes back from Setup.
            android.widget.Toast.makeText(context, "Add an API key first.", android.widget.Toast.LENGTH_SHORT).show()
            focusManager.clearFocus()
            onNavigateSetup()
        } else {
            val accepted = agentEngine.startTask(TextAttachments.compose(prompt, file), imgB64, mime)
            if (accepted) {
                inputText = ""
                pendingFile = null
                pendingImageBitmap = null
                pendingImageBase64 = null
                focusManager.clearFocus()
            }
        }
    }

    // Auto-scroll to the newest message, unless the user scrolled up to read something. Their own
    // message and opening another chat always scroll.
    val chatKey = shownMessages.firstOrNull()?.id
    var scrolledChat by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(chatKey, shownMessages.size, jump) {
        val last = shownMessages.lastIndex
        if (last < 0) return@LaunchedEffect
        val target = jump?.takeIf { it !== handledJump }?.let { j -> shownMessages.indexOfFirst { it.id == j.messageId } } ?: -1
        if (target >= 0) {
            handledJump = jump
            scrolledChat = chatKey
            listState.scrollToItem(target)
            return@LaunchedEffect
        }
        if (scrolledChat != chatKey) {
            scrolledChat = chatKey
            listState.scrollToItem(last)
            return@LaunchedEffect
        }
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: last
        if (lastVisible >= last - 3 || shownMessages[last].role == MessageRole.USER) listState.animateScrollToItem(last)
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            SessionDrawerContent(
                agentEngine = agentEngine,
                chatRepository = agentEngine.chatRepository,
                onCloseDrawer = { coroutineScope.launch { drawerState.close() } },
                onLeaveChat = { leaveChat(it) },
                onOpenMessage = { sessionId, messageId ->
                    jump = MessageJump(messageId)
                    agentEngine.switchSession(sessionId)
                }
            )
        }
    ) {
        Scaffold(
            modifier = modifier.fillMaxSize(),
            containerColor = DarkBackground,
            topBar = {
                Column {
                    TopAppBar(
                        navigationIcon = {
                            IconButton(onClick = { coroutineScope.launch { drawerState.open() } }) {
                                Icon(Icons.Default.Menu, contentDescription = "Menu and chats", tint = TextWhite)
                            }
                        },
                        title = {
                            Column {
                                Text(
                                    text = currentSession?.title?.take(28)?.takeIf { it.isNotBlank() } ?: "AMC",
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                // Connection and model on one quiet line; tap it to change the model.
                                val (dotColor, statusLabel) = when (connectionStatus) {
                                    is ConnectionStatus.Connected -> Pair(StatusOnline, "Connected")
                                    is ConnectionStatus.Connecting -> Pair(YellowWarning, "Connecting")
                                    is ConnectionStatus.AuthFailed -> Pair(RedEmergency, "Token mismatch")
                                    else -> Pair(TextMuted, "Offline")
                                }
                                val costSuffix = if (metrics.estimatedCostUsd > 0.0) {
                                    " · \$${String.format(Locale.US, "%.4f", metrics.estimatedCostUsd)}"
                                } else ""
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.clickable { showModelPickerDialog = true }
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(dotColor)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "$statusLabel · ${modelConfig.modelName.ifEmpty { modelConfig.provider.defaultModel }}$costSuffix",
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        },
                        actions = {
                            // Security Preset selector dropdown
                            Box {
                                val isTurbo = securityPreset == SecurityPreset.TURBO
                                val presetIcon = when (securityPreset) {
                                    SecurityPreset.AUTONOMOUS -> Icons.Default.SmartToy
                                    SecurityPreset.DEFAULT -> Icons.Default.Shield
                                    SecurityPreset.FULL_MACHINE -> Icons.Default.Storage
                                    SecurityPreset.TURBO -> Icons.Default.Bolt
                                    SecurityPreset.CUSTOM -> Icons.Default.Tune
                                }

                                Surface(
                                    onClick = { presetMenuExpanded = true },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isTurbo) AccentPrimary.copy(alpha = 0.15f) else DarkCard,
                                    border = BorderStroke(
                                        1.dp,
                                        if (isTurbo) AccentPrimary.copy(alpha = 0.5f) else BorderSubtle
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = presetIcon,
                                            contentDescription = null,
                                            tint = if (isTurbo) AccentPrimary else TextWhite,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = securityPreset.title,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isTurbo) AccentPrimary else TextSecondary
                                        )
                                        Icon(
                                            imageVector = Icons.Default.ArrowDropDown,
                                            contentDescription = null,
                                            tint = TextMuted,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }

                                DropdownMenu(
                                    expanded = presetMenuExpanded,
                                    onDismissRequest = { presetMenuExpanded = false }
                                ) {
                                    SecurityPreset.entries.forEach { preset ->
                                        val isSelected = preset == securityPreset
                                        DropdownMenuItem(
                                            text = {
                                                Column(modifier = Modifier.padding(vertical = 2.dp)) {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        val icon = when (preset) {
                                                            SecurityPreset.AUTONOMOUS -> Icons.Default.SmartToy
                                                            SecurityPreset.DEFAULT -> Icons.Default.Shield
                                                            SecurityPreset.FULL_MACHINE -> Icons.Default.Storage
                                                            SecurityPreset.TURBO -> Icons.Default.Bolt
                                                            SecurityPreset.CUSTOM -> Icons.Default.Tune
                                                        }
                                                        Icon(
                                                            icon,
                                                            contentDescription = null,
                                                            tint = if (isSelected) AccentPrimary else TextMuted,
                                                            modifier = Modifier.size(15.dp)
                                                        )
                                                        Spacer(modifier = Modifier.width(6.dp))
                                                        Text(
                                                            text = preset.title,
                                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                            color = if (isSelected) AccentPrimary else TextWhite,
                                                            fontSize = 12.sp
                                                        )
                                                        if (isSelected) {
                                                            Spacer(modifier = Modifier.width(6.dp))
                                                            Icon(Icons.Default.Check, contentDescription = null, tint = AccentPrimary, modifier = Modifier.size(14.dp))
                                                        }
                                                    }
                                                    Text(
                                                        text = preset.description,
                                                        style = MaterialTheme.typography.bodySmall.copy(color = TextMuted, fontSize = 10.sp),
                                                        maxLines = 2
                                                    )
                                                }
                                            },
                                            onClick = {
                                                agentEngine.setSecurityPreset(preset)
                                                presetMenuExpanded = false
                                            }
                                        )
                                    }
                                }
                            }

                            // Agent runs overview (badge = runs working right now)
                            IconButton(onClick = { showRunsInbox = true }) {
                                BadgedBox(badge = {
                                    if (activeRuns.isNotEmpty()) Badge(containerColor = AccentPrimary) { Text("${activeRuns.size}") }
                                }) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.List,
                                        contentDescription = if (activeRuns.isEmpty()) "Agent runs" else "Agent runs, ${activeRuns.size} running",
                                        tint = TextSecondary
                                    )
                                }
                            }

                            // New Chat button
                            IconButton(onClick = { leaveChat { agentEngine.createNewSession() } }) {
                                Icon(
                                    imageVector = Icons.Default.AddComment,
                                    contentDescription = "New chat",
                                    tint = TextSecondary
                                )
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkBackground)
                    )
                    HorizontalDivider(color = BorderSubtle, thickness = 1.dp)
                }
            },
            floatingActionButton = {
                if (isBusy) {
                    ExtendedFloatingActionButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            agentEngine.emergencyStop()
                        },
                        containerColor = RedEmergency,
                        contentColor = Color.White,
                        shape = RoundedCornerShape(12.dp),
                        icon = { Icon(Icons.Default.Stop, contentDescription = "Emergency stop") },
                        text = { Text("Stop") }
                    )
                }
            }
        ) { paddingValues ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                // One banner at a time: without a key nothing works, so that comes first.
                if (keyMissing) MissingKeyBanner(modelConfig.provider.displayName, onSetUp = onNavigateSetup)
                // Connection banner: only while Termux is not reachable
                else ConnectionBanner(
                    status = connectionStatus,
                    onReconnect = { bridgeClient.reconnectIfDisconnected(force = true) },
                    onBoost = {
                        coroutineScope.launch {
                            bridgeClient.forceReconnect()
                            if (bridgeClient.connectionStatus.value is ConnectionStatus.Connected) {
                                bridgeClient.triggerBoost()
                                android.widget.Toast.makeText(context, "Termux boost requested.", android.widget.Toast.LENGTH_SHORT).show()
                            } else if (!TermuxBridgeClient.isIgnoringBatteryOptimizations(context, "com.termux")) {
                                try {
                                    context.startActivity(TermuxBridgeClient.getTermuxBatterySettingsIntent())
                                } catch (e: Exception) {
                                    // ignore
                                }
                            }
                        }
                    }
                )

                // Discovered Artifacts Strip
                if (artifacts.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Artifacts:", style = MaterialTheme.typography.labelSmall.copy(color = TextMuted, fontSize = 10.sp))
                        artifacts.forEach { item ->
                            val icon = when (item.type) {
                                ArtifactType.IMAGE -> Icons.Default.Image
                                ArtifactType.HTML -> Icons.Default.Html
                                ArtifactType.CODE -> Icons.Default.Code
                                ArtifactType.MARKDOWN -> Icons.Default.Description
                                else -> Icons.AutoMirrored.Filled.Article
                            }
                            AssistChip(
                                onClick = {
                                    viewingArtifactPath = item.path
                                    coroutineScope.launch {
                                        agentEngine.loadArtifactContent(item)
                                    }
                                },
                                label = { Text(item.filename, fontSize = 11.sp, maxLines = 1) },
                                leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = AccentPrimary) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = DarkCardElevated,
                                    labelColor = TextWhite
                                ),
                                border = AssistChipDefaults.assistChipBorder(enabled = true, borderColor = BorderSubtle)
                            )
                        }
                    }
                }

                // Chat Messages List
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(vertical = 12.dp)
                ) {
                    if (messages.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 40.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "What should the agent do?",
                                        style = MaterialTheme.typography.headlineSmall,
                                        color = TextWhite
                                    )
                                    Text(
                                        text = "Give it a task. It plans, runs commands on this phone, checks the results and reports back.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TextMuted,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                    )
                                }
                            }
                        }
                    }

                    if (messages.isEmpty()) {
                        item {
                            EmptyStateSuggestions(
                                onPick = { text ->
                                    inputText = text
                                    runCatching { inputFocus.requestFocus() }
                                },
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                        }
                    }

                    items(shownMessages, key = { it.id }) { msg ->
                        MessageBubble(
                            message = msg,
                            toolResults = toolResults,
                            active = isBusy && msg.id == activeMessageId,
                            modifier = Modifier
                                .animateItem()
                                .pointerInput(msg.id) {
                                    detectTapGestures(onLongPress = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        actionMessage = msg
                                    })
                                },
                            pendingApproval = pendingApproval,
                            onApproveTool = { toolId -> agentEngine.approvePendingAction(toolId) },
                            onRejectTool = { toolId -> agentEngine.rejectPendingAction(toolId) }
                        )
                    }
                }

                // Live plan / progress of the autonomous run
                AgentProgressPanel(
                    plan = plan,
                    isBusy = isBusy,
                    currentStep = currentStep,
                    maxSteps = maxSteps,
                    queuedInputs = queuedInputs
                )

                // Quick Action Hardware Toolbar
                QuickActionToolbar(
                    onActionSelected = { prompt ->
                        // Fill the input rather than sending: the user reads and edits it, then sends.
                        inputText = prompt
                        runCatching { inputFocus.requestFocus() }
                    },
                    templates = templates,
                    onAddTemplate = { editedTemplate = PromptTemplate("", inputText.trim().take(PromptTemplate.MAX_PROMPT_CHARS)) },
                    onEditTemplate = { editedTemplate = it }
                )

                // Modern Floating Input Container with Vision Attachment
                Surface(
                    color = DarkCard,
                    shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                    border = BorderStroke(1.dp, BorderSubtle),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        pendingFile?.let { file -> PendingFileChip(file, onRemove = { pendingFile = null }) }

                        // Pending Image Preview Chip
                        if (pendingImageBitmap != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 12.dp, top = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Image(
                                        bitmap = pendingImageBitmap!!.asImageBitmap(),
                                        contentDescription = "Preview",
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Image attached (vision ready)",
                                        style = MaterialTheme.typography.labelSmall.copy(color = AccentPrimary, fontWeight = FontWeight.Bold)
                                    )
                                }

                                IconButton(
                                    onClick = {
                                        pendingImageBitmap = null
                                        pendingImageBase64 = null
                                    },
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(Icons.Default.Close, contentDescription = "Remove", tint = TextMuted, modifier = Modifier.size(16.dp))
                                }
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Vision Attachment Button
                            Box {
                                IconButton(
                                    onClick = { showAttachMenu = true },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.AttachFile,
                                        contentDescription = "Attach an image or file",
                                        tint = if (pendingImageBitmap != null || pendingFile != null) AccentPrimary else TextMuted,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }

                                DropdownMenu(
                                    expanded = showAttachMenu,
                                    onDismissRequest = { showAttachMenu = false },
                                    modifier = Modifier.background(DarkCard)
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Take a photo", color = TextWhite) },
                                        leadingIcon = { Icon(Icons.Default.PhotoCamera, contentDescription = null, tint = AccentPrimary) },
                                        onClick = {
                                            showAttachMenu = false
                                            launchPicker(context) { cameraLauncher.launch(null) }
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Choose from gallery", color = TextWhite) },
                                        leadingIcon = { Icon(Icons.Default.Image, contentDescription = null, tint = AccentPrimary) },
                                        onClick = {
                                            showAttachMenu = false
                                            launchPicker(context) { galleryLauncher.launch("image/*") }
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Attach a text file", color = TextWhite) },
                                        leadingIcon = { Icon(Icons.Default.Description, contentDescription = null, tint = AccentPrimary) },
                                        onClick = {
                                            showAttachMenu = false
                                            launchPicker(context) { fileLauncher.launch(arrayOf("*/*")) }
                                        }
                                    )
                                }
                            }

                            TextField(
                                value = inputText,
                                onValueChange = { inputText = it },
                                placeholder = {
                                    Text(
                                        when {
                                            pendingImageBitmap != null -> "Ask about the image..."
                                            pendingFile != null -> "Ask about the file..."
                                            isBusy -> "Add instructions while the agent works..."
                                            else -> "Give the agent a task..."
                                        },
                                        fontSize = 12.5.sp,
                                        color = TextMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, color = TextWhite),
                                modifier = Modifier.weight(1f).focusRequester(inputFocus),
                                colors = TextFieldDefaults.colors(
                                    focusedContainerColor = Color.Transparent,
                                    unfocusedContainerColor = Color.Transparent,
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    focusedTextColor = TextWhite,
                                    unfocusedTextColor = TextWhite
                                ),
                                maxLines = 4,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                keyboardActions = KeyboardActions(onSend = { submit() })
                            )

                            // Speech-to-Text Microphone
                            VoiceInputButton(
                                modifier = Modifier.size(36.dp),
                                onStart = { textBeforeVoice = inputText },
                                onSpeechResult = { spokenText ->
                                    // Partial results replace each other, never what was typed before.
                                    inputText = if (textBeforeVoice.isBlank()) spokenText else textBeforeVoice.trimEnd() + " " + spokenText
                                }
                            )

                            // Send Button
                            val canSend = inputText.isNotBlank() || pendingImageBase64 != null || pendingFile != null
                            val sendColor by animateColorAsState(
                                targetValue = if (canSend) AccentPrimary else DarkCardElevated,
                                label = "sendColor"
                            )
                            val sendTint by animateColorAsState(
                                targetValue = if (canSend) Color.Black else TextMuted,
                                label = "sendTint"
                            )
                            Surface(
                                onClick = {
                                    if (canSend) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        submit()
                                    }
                                },
                                shape = RoundedCornerShape(8.dp),
                                color = sendColor,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Send,
                                        contentDescription = "Send",
                                        tint = sendTint,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Long-press menu for a message: copy, edit, send again, read aloud
    actionMessage?.let { message ->
        val resend: () -> Unit = {
            agentEngine.startTask(message.text, message.imageBase64, message.imageMimeType)
            actionMessage = null
        }
        val edit: () -> Unit = {
            val (typed, file) = TextAttachments.split(message.text)
            inputText = typed
            pendingFile = file
            pendingImageBase64 = message.imageBase64
            pendingImageMimeType = message.imageMimeType ?: "image/jpeg"
            pendingImageBitmap = message.imageBase64?.let { b64 ->
                runCatching {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }.getOrNull()
            }
            actionMessage = null
            runCatching { inputFocus.requestFocus() }
        }
        val isUser = message.role == MessageRole.USER
        val readable = message.role == MessageRole.ASSISTANT && message.text.isNotBlank()
        MessageActionsSheet(
            message = message,
            onResend = if (isUser) resend else null,
            onDismiss = { actionMessage = null },
            onEdit = if (isUser && !isBusy) edit else null,
            onReadAloud = if (readable) ({ readAloud.speak(message.text); actionMessage = null }) else null,
            onStopReading = if (readable && reading) ({ readAloud.stop(); actionMessage = null }) else null,
            onSaveAsPrompt = if (isUser && prefs != null) ({
                val typed = TextAttachments.split(message.text).first
                editedTemplate = PromptTemplate("", typed.take(PromptTemplate.MAX_PROMPT_CHARS))
                actionMessage = null
            }) else null,
            onRegenerate = if (!isBusy && agentEngine.canRegenerate(message.id)) ({
                agentEngine.regenerateLastAnswer()
                actionMessage = null
            }) else null
        )
    }

    editedTemplate?.let { edited ->
        val existing = templates.firstOrNull { it === edited }
        fun store(list: List<PromptTemplate>) {
            templates = list
            prefs?.savePromptTemplates(list)
            editedTemplate = null
        }
        PromptTemplateDialog(
            initial = edited,
            takenNames = templates.filter { it !== existing }.map { it.name },
            onSave = { saved ->
                when {
                    existing != null -> store(templates.map { if (it === existing) saved else it })
                    templates.size >= PromptTemplate.MAX_COUNT ->
                        android.widget.Toast.makeText(context, "You can save up to ${PromptTemplate.MAX_COUNT} prompts. Delete one first.", android.widget.Toast.LENGTH_LONG).show()
                    else -> store(listOf(saved) + templates)
                }
            },
            onDelete = existing?.let { { store(templates.filter { it !== existing }) } },
            onDismiss = { editedTemplate = null }
        )
    }

    leaveAction?.let { action ->
        StopTaskDialog(
            onStop = {
                leaveAction = null
                action()
            },
            onDismiss = { leaveAction = null }
        )
    }

    if (showRunsInbox) {
        val repo = agentEngine.chatRepository
        val recentFlow = remember(repo) { repo?.recentRunsFlow() ?: kotlinx.coroutines.flow.flowOf(emptyList()) }
        RunsInboxDialog(
            active = activeRuns,
            recentFlow = recentFlow,
            chats = repo,
            audit = repo?.auditLogger,
            canOpenChat = !isBusy,
            onStop = { runId -> com.agent.mobile.agent.RunRegistry.stop(runId) },
            onStopAll = { com.agent.mobile.agent.RunRegistry.stopAll() },
            onOpenChat = { sessionId ->
                agentEngine.switchSession(sessionId)
                showRunsInbox = false
            },
            onDismiss = { showRunsInbox = false }
        )
    }

    // Artifact Viewer Dialog
    if (viewingArtifact != null) {
        ArtifactViewerDialog(
            artifact = viewingArtifact,
            onDismiss = { viewingArtifactPath = null },
            onExecuteInTermux = { cmd ->
                agentEngine.startTask(cmd)
            },
            onRetryLoad = {
                coroutineScope.launch {
                    agentEngine.loadArtifactContent(viewingArtifact)
                }
            }
        )
    }

    // Quick Model Picker Dialog
    if (showModelPickerDialog) {
        QuickModelPickerDialog(
            currentConfig = modelConfig,
            preferenceManager = agentEngine.preferenceManager,
            onDismiss = { showModelPickerDialog = false },
            onNeedsKey = {
                showModelPickerDialog = false
                onNavigateSetup()
            },
            onModelSelected = { newConfig ->
                agentEngine.setModelConfig(newConfig)
                showModelPickerDialog = false
            }
        )
    }
}

/** The text file that will be sent with the next message. */
@Composable
internal fun PendingFileChip(file: TextAttachment, onRemove: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Default.Description, contentDescription = null, tint = AccentPrimary, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = file.name + if (file.truncated) " (cut off)" else "",
            style = MaterialTheme.typography.labelLarge,
            color = TextWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onRemove) {
            Icon(Icons.Default.Close, contentDescription = "Remove file", tint = TextMuted, modifier = Modifier.size(16.dp))
        }
    }
}

/** Compared by identity, so opening the same result twice scrolls twice. */
private class MessageJump(val messageId: String)

/** Asks before opening another chat ends the task that is running in this one. */
@Composable
internal fun StopTaskDialog(onStop: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkCard,
        title = { Text("Stop the running task?", style = MaterialTheme.typography.titleMedium, color = TextWhite) },
        text = {
            Text(
                "The agent is still working in this chat. Leaving the chat stops it.",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary
            )
        },
        confirmButton = {
            TextButton(onClick = onStop) { Text("Stop and leave", style = MaterialTheme.typography.labelLarge, color = RedText) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Keep working", style = MaterialTheme.typography.labelLarge, color = AccentPrimary) }
        }
    )
}

private const val MAX_SAVED_DRAFT_CHARS = 20_000

/** Opens the camera or gallery; a phone without a matching app gets a message instead of a crash. */
private fun launchPicker(context: Context, launch: () -> Unit) {
    try {
        launch()
    } catch (e: android.content.ActivityNotFoundException) {
        android.widget.Toast.makeText(context, "No app for this on the device.", android.widget.Toast.LENGTH_SHORT).show()
    } catch (e: SecurityException) {
        android.widget.Toast.makeText(context, "The app could not be opened: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
    }
}

/** Turns a photo upright: cameras store portrait shots sideways plus an EXIF note, which JPEG re-encoding drops. */
private fun uprightBitmap(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
    val degrees = try {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            when (android.media.ExifInterface(stream).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
    } catch (e: java.io.IOException) {
        0f
    }
    if (degrees == 0f) return bitmap
    val matrix = android.graphics.Matrix().apply { postRotate(degrees) }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

private suspend fun processImageUri(context: Context, uri: Uri): Triple<String, String, Bitmap?>? = withContext(Dispatchers.IO) {
    try {
        val mime = context.contentResolver.getType(uri) ?: "image/jpeg"
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOptions)
        }

        val maxDim = 1280
        var inSampleSize = 1
        if (boundsOptions.outHeight > maxDim || boundsOptions.outWidth > maxDim) {
            val halfHeight = boundsOptions.outHeight / 2
            val halfWidth = boundsOptions.outWidth / 2
            while ((halfHeight / inSampleSize) >= maxDim || (halfWidth / inSampleSize) >= maxDim) {
                inSampleSize *= 2
            }
        }

        val decodeOptions = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
        }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        }?.let { uprightBitmap(context, uri, it) } ?: return@withContext null

        val byteStream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, byteStream)
        val b64 = Base64.encodeToString(byteStream.toByteArray(), Base64.NO_WRAP)
        Triple(b64, "image/jpeg", bitmap)
    } catch (t: Throwable) {
        Log.e("ChatScreen", "Error processing image: ${t.message}", t)
        null
    }
}

@Composable
private fun QuickModelPickerDialog(
    currentConfig: ModelConfig,
    preferenceManager: PreferenceManager? = null,
    onDismiss: () -> Unit,
    onNeedsKey: () -> Unit,
    onModelSelected: (ModelConfig) -> Unit
) {
    var selectedProvider by remember { mutableStateOf(currentConfig.provider) }
    var selectedModel by remember { mutableStateOf(currentConfig.modelName) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = DarkCard,
            border = BorderStroke(1.dp, BorderSubtle),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Select model",
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold,
                            color = TextWhite
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = TextMuted)
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Provider",
                        style = MaterialTheme.typography.labelSmall.copy(color = TextMuted)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ProviderType.entries.forEach { provider ->
                            val isSelected = selectedProvider == provider
                            Surface(
                                onClick = {
                                    selectedProvider = provider
                                    selectedModel = provider.defaultModel
                                },
                                shape = RoundedCornerShape(6.dp),
                                color = if (isSelected) AccentPrimary.copy(alpha = 0.15f) else DarkSurface,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) AccentPrimary else BorderSubtle
                                )
                            ) {
                                Text(
                                    text = provider.displayName,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        color = if (isSelected) AccentPrimary else TextSecondary,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                    )
                                )
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Suggested models (${selectedProvider.displayName})",
                        style = MaterialTheme.typography.labelSmall.copy(color = TextMuted)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        selectedProvider.suggestedModels.forEach { model ->
                            val isSelected = selectedModel == model
                            FilterChip(
                                selected = isSelected,
                                onClick = { selectedModel = model },
                                label = { Text(model, fontSize = 11.sp, fontFamily = FontFamily.Monospace) },
                                shape = RoundedCornerShape(6.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = AccentPrimary.copy(alpha = 0.2f),
                                    selectedLabelColor = AccentPrimary
                                )
                            )
                        }
                    }
                }

                val savedKey = if (selectedProvider == currentConfig.provider) currentConfig.apiKey
                    else preferenceManager?.loadProviderProfile(selectedProvider)?.apiKey.orEmpty()
                val needsKey = ProviderKeys.isMissing(selectedProvider, savedKey)
                if (needsKey) {
                    Text(
                        text = "No API key for ${selectedProvider.displayName} yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = YellowWarning
                    )
                }
                Button(
                    onClick = {
                        if (needsKey) {
                            onNeedsKey()
                            return@Button
                        }
                        val newConfig = if (selectedProvider == currentConfig.provider) {
                            currentConfig.copy(
                                modelName = selectedModel
                            )
                        } else {
                            val profile = preferenceManager?.loadProviderProfile(selectedProvider)
                            ModelConfig(
                                provider = selectedProvider,
                                modelName = selectedModel,
                                apiKey = profile?.apiKey ?: "",
                                baseUrl = profile?.baseUrl ?: selectedProvider.defaultBaseUrl,
                                fallbackProvider = currentConfig.fallbackProvider,
                                fallbackModelName = currentConfig.fallbackModelName,
                                fallbackApiKey = currentConfig.fallbackApiKey,
                                fallbackBaseUrl = currentConfig.fallbackBaseUrl
                            )
                        }
                        onModelSelected(newConfig)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentPrimary, contentColor = DarkBackground)
                ) {
                    Text(if (needsKey) "Add a key in Setup" else "Apply", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
