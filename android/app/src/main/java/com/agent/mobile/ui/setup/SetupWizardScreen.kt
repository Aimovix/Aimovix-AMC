package com.agent.mobile.ui.setup

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agent.mobile.data.model.ConnectionStatus
import com.agent.mobile.core.termux.TermuxPairing
import com.agent.mobile.core.termux.TermuxRunCommand
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.launch
import com.agent.mobile.data.network.TermuxBridgeClient
import com.agent.mobile.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetupWizardScreen(
    bridgeClient: TermuxBridgeClient,
    savedToken: String,
    onTokenChanged: (String) -> Unit,
    onNavigateChat: () -> Unit = {},
    modifier: Modifier = Modifier,
    /** The AI model step on top; receives the function that opens a web page. */
    aiModelStep: @Composable (openUrl: (String) -> Unit) -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val connectionStatus by bridgeClient.connectionStatus.collectAsState()
    var inputToken by remember { mutableStateOf(savedToken) }
    val coroutineScope = rememberCoroutineScope()
    // Live checklist: re-read on resume, on every connection change, and after each action.
    var facts by remember {
        mutableStateOf(readSetupFacts(context, bridgeClient.connectionStatus.value is ConnectionStatus.Connected))
    }
    var notice by remember { mutableStateOf<SetupNotice?>(null) }
    var pairing by remember { mutableStateOf(false) }
    // The user went to Termux to paste the first-time line: pair as soon as AMC is in front again.
    var pairOnReturn by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var phoneNotice by remember { mutableStateOf<SetupNotice?>(null) }
    var showDisclosure by remember { mutableStateOf(false) }
    var showManual by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(connectionStatus) {
        facts = readSetupFacts(context, connectionStatus is ConnectionStatus.Connected)
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        facts = readSetupFacts(context, connectionStatus is ConnectionStatus.Connected)
        notice = if (granted) null else SetupNotice("Permission was not granted. You can still pair with the token under Manual setup.")
    }

    fun openUrl(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            notice = SetupNotice("Could not open the browser. Open $url yourself.")
        }
    }

    fun startPairing() {
        pairing = true
        notice = SetupNotice("Asking Termux for the bridge token…")
        coroutineScope.launch {
            val outcome = TermuxPairing.pair(context)
            pairing = false
            when (outcome) {
                is TermuxPairing.Outcome.Paired -> {
                    notice = null
                    inputToken = outcome.token
                    onTokenChanged(outcome.token)
                    bridgeClient.forceReconnect(outcome.token)
                }
                TermuxPairing.Outcome.NotInstalled -> notice = SetupNotice(
                    message = "The bridge is not installed yet. If the installer is still running in Termux, wait for " +
                        "\"Setup complete\" and tap Start & pair again. Otherwise install it here:",
                    canInstallBridge = true
                )
                is TermuxPairing.Outcome.NeedsExternalApps -> notice = SetupNotice(
                    message = outcome.message,
                    // Shown in the step itself unless Termux accepted commands before.
                    command = TermuxRunCommand.ALLOW_EXTERNAL_APPS_COMMAND
                        .takeIf { TermuxRunCommand.externalApps(context) == TermuxRunCommand.ExternalApps.ALLOWED }
                )
                is TermuxPairing.Outcome.Failed -> notice = SetupNotice(outcome.message)
            }
            facts = readSetupFacts(context, connectionStatus is ConnectionStatus.Connected)
        }
    }

    /** Copies the first-time line and opens Termux; coming back pairs. */
    fun prepareTermux() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Termux command", TermuxRunCommand.FIRST_TIME_COMMAND))
        if (TermuxBridgeClient.openTermuxApp(context)) {
            pairOnReturn = true
            Toast.makeText(context, "Copied. Long press in Termux, Paste, then Enter.", Toast.LENGTH_LONG).show()
        } else {
            notice = SetupNotice("The line is copied. Open Termux yourself, paste it and press Enter.")
        }
    }

    fun installBridge() {
        val started = TermuxRunCommand.start(context, TermuxRunCommand.INSTALL_SCRIPT, "AMC: install bridge", background = false)
        notice = SetupNotice(
            if (started) {
                "The installer is running in Termux. When it says 'Setup complete', press Start & pair again."
            } else {
                "Could not open Termux. Copy the setup command under Manual setup instead."
            }
        )
    }

    fun onStepAction(step: SetupStep) {
        when (step) {
            SetupStep.TERMUX, SetupStep.TERMUX_API -> setupStepUrl(step)?.let { openUrl(it) }
            SetupStep.RUN_COMMAND -> permissionLauncher.launch(TermuxRunCommand.PERMISSION)
            SetupStep.BACKGROUND -> {
                try {
                    context.startActivity(TermuxBridgeClient.getTermuxBatterySettingsIntent())
                } catch (e: Exception) {
                    notice = SetupNotice("Open Android settings, then Apps, Termux, Battery, and choose Unrestricted.")
                }
            }
            SetupStep.AMC_BACKGROUND -> {
                val ask = android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:${context.packageName}")
                )
                val list = android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                if (!com.agent.mobile.phone.PhoneControlSetup.startFirst(context, listOf(ask, list))) {
                    notice = SetupNotice("Open Android settings, then Apps, AMC, Battery, and choose Unrestricted.")
                }
            }
            SetupStep.PAIRED -> if (needsFirstTimeCommand(facts)) prepareTermux() else startPairing()
            else -> Unit // phone control steps are handled by onPhoneStepAction
        }
    }

    /** Runs the commands through Shizuku when it is ready; otherwise shows the ADB command to copy. */
    fun switchOffPhantomKiller() {
        val killer = com.agent.mobile.core.termux.PhantomProcessKiller
        if (facts.shizuku != com.agent.mobile.phone.ShizukuShell.Status.READY) {
            phoneNotice = SetupNotice(
                "Run this once on a computer with ADB (USB or wireless debugging), or set up Shizuku first:",
                command = killer.ADB_COMMAND
            )
            return
        }
        coroutineScope.launch {
            val failed = killer.COMMANDS.mapNotNull { args ->
                val r = try {
                    com.agent.mobile.phone.ShizukuShell.run(context, args, 10_000L)
                } catch (e: Exception) {
                    null
                }
                if (r == null || r.exitCode != 0) args.joinToString(" ") else null
            }
            // The settings key does not exist before Android 14; the device_config lines are what matter.
            val essentialFailed = failed.any { it.contains("device_config") }
            if (essentialFailed) {
                phoneNotice = SetupNotice("Shizuku could not change it. Run this on a computer with ADB:", command = killer.ADB_COMMAND)
            } else {
                killer.markHandled(context)
                phoneNotice = SetupNotice("Done. Android no longer stops Termux's background processes.")
            }
            facts = readSetupFacts(context, connectionStatus is ConnectionStatus.Connected)
        }
    }

    fun onPhoneStepAction(step: SetupStep) {
        phoneNotice = null
        val ph = com.agent.mobile.phone.PhoneControlSetup
        when (step) {
            SetupStep.RESTRICTED_SETTINGS -> {
                if (ph.startFirst(context, listOf(ph.appInfoIntent(context)))) {
                    ph.markRestrictedSettingsVisited(context)
                } else {
                    phoneNotice = SetupNotice("Open Android settings → Apps → AMC, then ⋮ → Allow restricted settings.")
                }
            }
            SetupStep.ACCESSIBILITY -> showDisclosure = true
            SetupStep.NOTIFICATIONS -> if (!ph.startFirst(context, ph.notificationAccessIntents(context))) {
                phoneNotice = SetupNotice("Open Android settings → Notifications → Device & app notifications (or Notification access) → AMC.")
            }
            SetupStep.USAGE_STATS -> if (!ph.startFirst(context, ph.usageAccessIntents(context))) {
                phoneNotice = SetupNotice("Open Android settings → Apps → Special app access → Usage access → AMC.")
            }
            SetupStep.SHIZUKU -> when (facts.shizuku) {
                com.agent.mobile.phone.ShizukuShell.Status.NOT_INSTALLED -> openUrl(com.agent.mobile.phone.ShizukuShell.DOWNLOAD_URL)
                com.agent.mobile.phone.ShizukuShell.Status.NOT_RUNNING -> {
                    val launch = context.packageManager.getLaunchIntentForPackage(com.agent.mobile.phone.ShizukuShell.PACKAGE)
                    if (launch == null || !ph.startFirst(context, listOf(launch))) phoneNotice = SetupNotice("Open the Shizuku app and start it.")
                }
                com.agent.mobile.phone.ShizukuShell.Status.NO_PERMISSION -> if (!com.agent.mobile.phone.ShizukuShell.requestPermission()) {
                    phoneNotice = SetupNotice("Shizuku stopped. Start it again in the Shizuku app.")
                }
                com.agent.mobile.phone.ShizukuShell.Status.READY -> Unit
            }
            SetupStep.PHANTOM_KILLER -> switchOffPhantomKiller()
            else -> Unit
        }
        facts = readSetupFacts(context, connectionStatus is ConnectionStatus.Connected)
    }

    if (showDisclosure) {
        PhoneControlDisclosureDialog(
            onContinue = {
                showDisclosure = false
                val ph = com.agent.mobile.phone.PhoneControlSetup
                if (!ph.startFirst(context, ph.accessibilityIntents(context))) {
                    phoneNotice = SetupNotice("Open Android settings → Accessibility → AMC Phone Control.")
                }
            },
            onDismiss = { showDisclosure = false }
        )
    }

    var isTermuxIgnoringBattery by remember {
        mutableStateOf(TermuxBridgeClient.isIgnoringBatteryOptimizations(context, "com.termux"))
    }
    val scrollState = rememberScrollState()

    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                isTermuxIgnoringBattery = TermuxBridgeClient.isIgnoringBatteryOptimizations(context, "com.termux")
                facts = readSetupFacts(context, bridgeClient.connectionStatus.value is ConnectionStatus.Connected)
                bridgeClient.reconnectIfDisconnected(force = true)
                if (pairOnReturn) {
                    pairOnReturn = false
                    if (bridgeClient.connectionStatus.value !is ConnectionStatus.Connected && !pairing) startPairing()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = DarkBackground,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            "Setup",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextWhite
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkBackground)
                )
                HorizontalDivider(color = BorderSubtle, thickness = 1.dp)
            }
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(scrollState)
                .padding(16.dp)
        ) {
            aiModelStep { openUrl(it) }

            Spacer(modifier = Modifier.height(24.dp))

            Text(text = "Termux", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Chatting works without it. With Termux the agent can also run commands, scripts and files on this phone.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
            )

            // Live Connection Status Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = DarkCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "CONNECTION STATUS",
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = TextMuted,
                                fontWeight = FontWeight.Bold,
                                fontSize = 9.5.sp,
                                letterSpacing = 0.8.sp
                            )
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        when (val st = connectionStatus) {
                            is ConnectionStatus.Connected -> {
                                Text(
                                    "Connected (battery: ${st.info.batteryPercentage ?: "?"}%)",
                                    color = StatusOnline,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    maxLines = 2,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                )
                            }
                            is ConnectionStatus.Connecting -> {
                                Text("Connecting to Termux...", color = YellowWarning, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                            is ConnectionStatus.AuthFailed -> {
                                Text("Invalid authentication token", color = RedEmergency, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                            is ConnectionStatus.Error -> {
                                Text("Error: ${st.message}", color = RedEmergency, fontSize = 11.5.sp, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                            else -> {
                                Text("Disconnected (ws://127.0.0.1:8765)", color = TextMuted, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                TermuxBridgeClient.openTermuxApp(context)
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            border = BorderStroke(1.dp, BorderSubtle),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextWhite)
                        ) {
                            Icon(Icons.Default.Terminal, contentDescription = null, modifier = Modifier.size(14.dp), tint = AccentPrimary)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Open Termux", fontSize = 11.5.sp, maxLines = 1)
                        }

                        Button(
                            onClick = { bridgeClient.connect(inputToken) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentPrimary, contentColor = Color.Black),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Reconnect", fontWeight = FontWeight.Bold, fontSize = 11.5.sp, maxLines = 1)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            SetupChecklist(
                facts = facts,
                busy = pairing,
                notice = notice,
                onAction = { step -> onStepAction(step) },
                onInstallBridge = { installBridge() },
                onContinueToChat = onNavigateChat,
                onPairNow = { startPairing() }
            )

            Spacer(modifier = Modifier.height(16.dp))

            PhoneControlChecklist(
                facts = facts,
                notice = phoneNotice,
                onAction = { step -> onPhoneStepAction(step) }
            )

            Spacer(modifier = Modifier.height(16.dp))

            // The checklist above does all of this step by step; the manual way is for when it cannot.
            Surface(
                onClick = { showManual = !showManual },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = DarkCard
            ) {
                Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "Manual setup", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Downloads, setup command, token and bridge commands",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Icon(
                        if (showManual) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (showManual) "Hide manual setup" else "Show manual setup",
                        tint = TextMuted
                    )
                }
            }

            androidx.compose.animation.AnimatedVisibility(visible = showManual, enter = amcEnter(), exit = amcExit()) {
            Column(modifier = Modifier.padding(top = 20.dp)) {
            // Step 1: Install Termux & Termux:API
            Text(
                "Step 1: Install Termux & Termux:API",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = TextWhite)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Tap below to directly download both official APKs. Open the downloaded files to install them:",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, color = TextSecondary)
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        ApkDownloadHelper.downloadTermux(context)
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = DarkCardElevated, contentColor = TextWhite),
                    border = BorderStroke(1.dp, AccentPrimary.copy(alpha = 0.5f))
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp), tint = AccentPrimary)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("1. Termux APK", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }

                Button(
                    onClick = {
                        ApkDownloadHelper.downloadTermuxApi(context)
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = DarkCardElevated, contentColor = TextWhite),
                    border = BorderStroke(1.dp, AccentPrimary.copy(alpha = 0.5f))
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp), tint = AccentPrimary)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("2. Termux:API APK", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Step 2: 1-Click Setup Command
            Text(
                "Step 2: Run setup in Termux",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = TextWhite)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Copy this command, open Termux, and paste it. It installs Python and the Termux:API tools, then starts the bridge service:",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, color = TextSecondary)
            )
            Spacer(modifier = Modifier.height(10.dp))

            // Command Box
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = TerminalBg,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Text(
                    text = "curl -sL https://raw.githubusercontent.com/Aimovix/Aimovix-AMC/main/termux-bridge/setup.sh | bash",
                    color = TerminalGreen,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(12.dp)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Button(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = ClipData.newPlainText(
                        "AMC Setup",
                        "curl -sL https://raw.githubusercontent.com/Aimovix/Aimovix-AMC/main/termux-bridge/setup.sh | bash"
                    )
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(context, "Setup command copied. Paste it in Termux.", Toast.LENGTH_LONG).show()
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = AccentPrimary, contentColor = Color.Black),
                shape = RoundedCornerShape(8.dp)
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Copy setup command", fontWeight = FontWeight.Bold)
            }

            // Warning Box: Keep Termux in background, do not exit
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = YellowWarning.copy(alpha = 0.1f),
                border = BorderStroke(1.dp, YellowWarning.copy(alpha = 0.35f))
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = YellowWarning, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "After setup, leave Termux running in the background using the Home button. Avoid exiting or force-stopping it.",
                        color = TextWhite,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Step 3: Android Battery Optimization (Critical for background persistence)
            Text(
                "Step 3: Disable battery optimization for Termux",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = TextWhite)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Android may suspend background apps. Adjust these settings to improve connection reliability:",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, color = TextSecondary)
            )
            Spacer(modifier = Modifier.height(10.dp))

            // Dynamic Battery Optimization Status Card
            if (isTermuxIgnoringBattery) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = StatusOnline.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, StatusOnline.copy(alpha = 0.4f))
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, tint = StatusOnline, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "Battery optimization disabled",
                                color = StatusOnline,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Battery optimization for Termux is disabled. Android or device-specific limits may still stop background processes.",
                                color = TextWhite,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = RedEmergency.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, RedEmergency.copy(alpha = 0.4f))
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Warning, contentDescription = null, tint = RedEmergency, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "Battery optimization for Termux is enabled",
                                color = RedEmergency,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Android may suspend Termux in the background. Select 'Unrestricted' or 'Not optimized' in its battery settings.",
                                color = TextWhite,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Button(
                onClick = {
                    try {
                        context.startActivity(TermuxBridgeClient.getTermuxBatterySettingsIntent())
                    } catch (e: Exception) {
                        try {
                            context.startActivity(TermuxBridgeClient.getIgnoreBatteryOptimizationListIntent())
                        } catch (e2: Exception) {
                            Toast.makeText(context, "Open Android Settings -> Apps -> Termux -> Battery -> Unrestricted", Toast.LENGTH_LONG).show()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentPrimary, contentColor = Color.Black)
            ) {
                Icon(Icons.Default.BatteryChargingFull, contentDescription = null, modifier = Modifier.size(17.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Disable battery optimization for Termux",
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    maxLines = 2,
                    softWrap = true,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        try {
                            context.startActivity(TermuxBridgeClient.getTermuxNotificationSettingsIntent())
                        } catch (e: Exception) {
                            try {
                                context.startActivity(TermuxBridgeClient.getTermuxBatterySettingsIntent())
                            } catch (e2: Exception) {
                                Toast.makeText(context, "Open Settings -> Apps -> Termux -> Notifications", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                    border = BorderStroke(1.dp, BorderSubtle),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextWhite)
                ) {
                    Icon(Icons.Default.Notifications, contentDescription = null, modifier = Modifier.size(14.dp), tint = AccentPrimary)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Notifications", fontSize = 11.sp, maxLines = 1)
                }

                OutlinedButton(
                    onClick = {
                        try {
                            context.startActivity(TermuxBridgeClient.getDeveloperOptionsIntent())
                        } catch (e: Exception) {
                            Toast.makeText(context, "Open Developer options in Android Settings", Toast.LENGTH_LONG).show()
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                    border = BorderStroke(1.dp, BorderSubtle),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextWhite)
                ) {
                    Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(14.dp), tint = AccentPrimary)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Developer tools", fontSize = 11.sp, maxLines = 1)
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Step 4: Auth Token
            Text(
                "Step 4: Pair with the required security token",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = TextWhite)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Only needed without Quick connect: run 'amc token' in Termux, paste the token here and tap Connect now.",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, color = TextSecondary)
            )
            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = inputToken,
                onValueChange = { inputToken = it.trim() },
                label = { Text("Auth Token") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(8.dp),
                trailingIcon = {
                    IconButton(onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: ""
                        if (clip.isNotEmpty()) {
                            inputToken = clip
                            onTokenChanged(clip)
                            Toast.makeText(context, "Token pasted!", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Icon(Icons.Default.ContentPaste, contentDescription = "Paste from clipboard", tint = AccentPrimary)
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

            Spacer(modifier = Modifier.height(12.dp))

            Button(
                onClick = {
                    onTokenChanged(inputToken)
                    bridgeClient.forceReconnect(inputToken)
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = AccentPrimary, contentColor = Color.Black),
                shape = RoundedCornerShape(8.dp)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Connect now", fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Step 5: Termux Commands Cheatsheet
            Text(
                "Termux CLI commands (`amc`)",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = TextWhite)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = TerminalBg,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("amc boost    -> Restore wake lock and battery exemption", color = TerminalGreen, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    Text("amc start    -> Start the bridge in the background (wake lock)", color = TerminalGreen, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    Text("amc status   -> Show service status and authentication requirement", color = TerminalGreen, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    Text("amc restart  -> Restart the service", color = TerminalGreen, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    Text("amc logs     -> Show live daemon output", color = TerminalGreen, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    Text("amc stop     -> Stop the background service", color = TerminalGreen, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
            }
            }
        }
    }
}


