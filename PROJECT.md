# Aimovix-AMC Project Specification

## Overview

Aimovix-AMC (AI Mobile Center) is an autonomous on-device AI agent architecture for Android, bridging native mobile capabilities with a Linux execution environment in Termux. It empowers multimodal LLMs (Google Gemini, OpenAI, Anthropic Claude, Groq, OpenRouter, and local GGUF models) to plan and execute tasks using mobile shell utilities, file manipulation, hardware interfaces, and Termux:API.

## Release History and Version Alignment

- **v1.2.4**: Comprehensive engine hardening, bridge keep-alive grace windows, and initial Android architecture stabilization.
- **v1.2.5**: Connection stability hardening, full English localization, Room DB SQLite synchronization, Direct Boot keystore resiliency, and expanded E2E verification suites.
- **v1.3.0**: Autonomous agent: Autonomous security preset (default), multi-tool agent loop (files, web, memory, plan, notifications, self-scheduling), long-term memory, heartbeat, skills folder, steering while running, configurable step budget, and provider/context-window fixes.
- **v1.4.0**: Remote channel and sub-agents: Telegram channel gateway on the phone (pairing, approvals as buttons, persistent sessions, steering, photos, file delivery), `delegate_task` sub-agents, keyless `web_search`, `search_history`, `send_file`, persona (SOUL.md), installed-skills index in the prompt (incl. SKILL.md folders), voice input in the device language, legal texts version 2.
- **v1.9.0**: Unattended runs and a complete audit trail: opt-in unattended mode (fixed rule per action category instead of questions, never parks, fixed floor, prompt-injection guard, per-run limits, emergency brake for every run, run report and daily summary), SHA-256-chained audit log for every tool call (Room v3 migration, timeline, JSONL/Markdown export, retention), long-run support (context compaction, finish_task/ask_user, resume after app/phone restart, Telegram continuation, background jobs, file and page windows, edit_file, reconnect without double runs, conditions for schedules, list_runs, lessons from failures, parallel sub-agents), whole-app review fixes #29–#40, Markdown replies with code copy, edit and send, read aloud, share to AMC, launcher shortcuts, Quick Settings tile and an agent-runs overview; legal texts version 4.
- **v1.8.0**: Autonomy and one-tap local AI: background tasks pause at risky steps and continue after you approve (notification or Telegram), checkpoints and continuation chains for long runs, provider retry with backoff and fallback, bridge self-heal, loop detection, Telegram result delivery, battery and phantom-process setup steps; local AI setup runs as a resumable background worker with progress bar, speed and time left, one fix per error, and a model catalog verified against Hugging Face (sizes and SHA-256).
- **v1.7.0**: Phone Control: an accessibility service lets the agent read the screen as a compact element tree and operate apps (tap, type, scroll, swipe, system buttons, open apps, wait), screenshots for vision models (Android 11+ accessibility, Android 8–10 MediaProjection), notification tools (list, open, reply, dismiss, triggers), system intents (alarms, calendar, share, links, settings pages, clipboard, usage stats) and an optional Shizuku privileged shell. Every action goes through `PhoneToolPolicy`; messages, payments, installs, deletions, logins, calls, camera and settings changes always ask; banking, password and authenticator apps and security settings are blocked by default; visible "AMC is in control" overlay with Stop; Telegram screen control off by default; setup steps incl. Android 13 restricted settings; legal texts version 3.
- **v1.6.0**: Interactive: press and hold to copy or resend messages, quick actions and examples fill the input, live elapsed time and selectable output on tool lines, plan progress bar, swipe-to-delete chats with undo, a live setup checklist with one action per step (pairing outcomes classified and tested), and a "Try a command" policy simulator in Settings.
- **v1.5.0**: Calmer design: tone-based dark palette without borders or glows, one sans-serif type scale (monospace only for code and output), one corner-radius scale, equal-weight approval answers, single-line tool activity that folds away after success, plain-text agent replies, short reduced-motion-aware springs and press feedback, one-line connection banner.
- **v1.4.1**: Reliable Termux connection: fixes the bridge client staying in "Connecting" forever after a failed attempt or a wrong token, adds an auth watchdog and clearer errors, and adds Termux `RUN_COMMAND` integration (Quick connect pairing and automatic bridge start).

---

## § Feature Inventory

### Feature 1: Termux Disconnect Process Grace
The Termux bridge daemon maintains active command executions in detached sessions (`DETACHED_SESSIONS`) during transient WebSocket disconnections. A 30-second grace period preserves running tasks across brief app switches or sleep transitions, buffering streaming outputs until reconnection.

### Feature 2: Termux Wake-Lock Lifecycle
The bridge daemon ensures the device CPU remains active during intensive tasks via `termux-wake-lock`. Wake-locks are acquired on daemon startup or command execution and released reliably via `release_wake_lock()` during graceful shutdown, signal traps (`SIGINT`, `SIGTERM`), or daemon termination.

### Feature 3: Termux Battery Polling Resilience
System telemetry utilizes low-overhead kernel sysfs queries (`/sys/class/power_supply/battery`) for non-blocking status checks. If sysfs is inaccessible, it falls back to `termux-battery-status` with exponential backoff and circuit-breaker throttling to prevent loop freezes on unresponsive APIs.

### Feature 4: Termux Pipe & Task Resource Cleanup
Asyncio subprocess transports, standard input, standard output, and standard error file descriptors are explicitly closed via `cleanup_process_resources()`. This eliminates unclosed pipe warnings, descriptor leaks, and hangs across process lifecycles.

### Feature 5: Termux Null Handling & Symlinks
Path validation in `validate_file_path()` guards against path traversal while supporting symlinked shared storage paths configured under `~/storage/`. Protocol message handling defensively normalizes empty or null working directories and execution identifiers.

### Feature 6: Termux Bridge Test Suite Expansion
A comprehensive suite of unit tests covers authentication enforcement, origin header rejection, command timeouts, isolated state handling, process group signaling, and streaming buffer limits.

### Feature 7: Android Exponential Backoff
The Android bridge client calculates reconnection delays using jittered exponential backoff (1s minimum to 30s maximum) to avoid connection storms during daemon restarts or network disruptions.

### Feature 8: Android WakeLock Acquisition
`AgentForegroundService` acquires an Android `PARTIAL_WAKE_LOCK` with reference counting during active agent processing to prevent OS-level process freezing.

### Feature 9: Android Bridge Lifecycle Decoupling
The WebSocket client connection lifecycle is decoupled from UI activity lifecycles, maintaining background execution through foreground services and WorkManager background tasks.

### Feature 10: Android Reconnect Race Guard
Thread-safe coroutine mutexes prevent concurrent reconnection attempts when rapid connection state events occur simultaneously.

### Feature 11: Android Resilient Ping Timeouts
The bridge connection maintains a lightweight WebSocket heartbeat with ping intervals and timeout thresholds configured to prevent false-positive disconnects on congested mobile networks.

### Feature 12: Android Network Callback Integration
`ConnectivityManager.NetworkCallback` monitors real-time network interface switches (Wi-Fi, cellular) to trigger instant reconnection without waiting for polling timers.

### Feature 13: Android Protocol Asymmetry Fixes
Protocol message handling aligns all client requests (`execute`, `interrupt`, `read_file`, `write_file`, `read_file_base64`, `sys_info`) with symmetric daemon responses and structured error envelopes.

### Feature 14: Android Unit Test Suite Addition
The Kotlin codebase includes Robolectric and MockWebServer unit tests validating security filters, Room database operations, agent loop state transitions, and LLM SSE stream parsing.

### Feature 15: Android Room DB Synchronization
Chat sessions, message histories, and security audit logs are persisted via Room SQLite. State updates ensure in-memory state flows synchronize without UI flickering or concurrent race conditions.

### Feature 16: Direct Boot / Keystore Robustness
Encrypted preferences leverage Android Keystore (AES-256-GCM). Graceful handling informs users to unlock their device when encrypted storage cannot be accessed, preventing credential loss or silent fallback to plaintext.

### Feature 17: Deprecated API Migrations
Android components adhere to modern Jetpack and Kotlin idioms, utilizing Kotlin `Enum.entries`, type-safe Navigation arguments, and updated Compose Material3 APIs.

### Feature 18: Documentation & Version Alignment
All documentation, error strings, UI elements, and code comments are standardized in clear, consistent English across Android and Python components, matching the latest release specifications.

### Feature 19: E2E Testing Infrastructure
A unified E2E test runner (`tests/e2e/runner.py`) provides multi-tier test suites (Features, Boundaries, Combinations, Scenarios, and Adversarial Fuzzing) using ephemeral daemon process supervision.

### Feature 20: Final Integration & Adversarial Verification
Adversarial test cases verify resilience against malformed WebSocket frames, token brute-force attempts, process group killing, payload size limits, and command injection attacks.

### Feature 21: Telegram Channel Gateway
`TelegramGateway` long-polls the Telegram Bot API from the phone (no server or webhook). Only private chats of accounts paired with a single-use, 15-minute code (5 attempts) reach the agent. Each chat maps to a persistent AMC session; approvals are sent as inline buttons bound to the chat and time out as rejections; `/new`, `/stop`, `/status` and `/unpair` control the conversation. `ChannelGatewayService` (foreground service type `specialUse`) keeps it running and `BootReceiver` restarts it after reboot.

### Feature 22: Run Modes and Sub-Agents
`AutonomousAgentEngine.runHeadless` drives unattended (background), remote (channel) and sub-agent runs; approvals are resolved per mode (chat UI, channel buttons, parent run, or refused). `delegate_task` runs a sub-agent with a fresh context on the same bridge connection, streams its steps into the parent's tool card, forwards its approvals and cannot delegate further.

### Feature 23: Search, Recall, Delivery, Persona and Skills
`web_search` (DuckDuckGo HTML, no key), `search_history` (earlier conversations from Room), and `send_file` (upload to the channel chat or show in the artifact panel). The persona (`SOUL.md`) and the list of installed skills (`<name>.md` and `<name>/SKILL.md`) are added to every system prompt.

### Feature 24: Termux RUN_COMMAND Integration
`TermuxRunCommand` uses Termux's official RunCommandService intent (runtime permission `com.termux.permission.RUN_COMMAND`, `allow-external-apps = true`) to start the bridge and read the pairing token with a result `PendingIntent`. `BridgeStarter` restarts an unreachable bridge (rate-limited) for the app, background tasks and the Telegram channel. Termux refuses every command until `allow-external-apps` is on, so AMC remembers from each answer whether Termux accepts commands (`externalApps`): until it does, the pairing step shows `FIRST_TIME_COMMAND` (allow, then install the bridge) and pairs when the user comes back, and `BridgeStarter` stays quiet after a refusal because each try raises an error notification in Termux. The WebSocket bridge remains the command channel.

### Feature 25: Calm Design System
The theme keeps its token names (`DarkBackground`, `DarkCard`, `AccentPrimary`, ...) but builds depth from three surface tones, not from borders or glows. `Typography` uses one sans-serif family with a small scale and nothing below 11 sp; `CodeStyle` is the only monospace style. `AmcShapes` is the single corner-radius scale. `ui/theme/Motion.kt` provides `amcSpring`, `amcEnter`, `amcExit` and `Modifier.pressScale`; all of them respect the system "Remove animations" setting. Design rules: no dark patterns (no artificial urgency, no hidden or weakened answers in approvals, no looping attention animations), and both approval answers keep the same size and weight.

### Feature 26: Interactive Surfaces
Chat: `MessageActionsSheet` (press and hold: copy text, send again), `EmptyStateSuggestions` and the quick actions fill the input instead of sending, `StreamingTerminalCard` shows elapsed time while running (`formatElapsed`), long-press copies the command and the output is a `SelectionContainer`, `AgentProgressPanel` shows a progress bar and crossfades step icons, and the approval request and its result swap with `amcContentTransform`. Drawer: `SessionRow` uses `SwipeToDismissBox`; deletion is reversible through an undo snackbar and is committed when the window closes or the drawer closes. Setup: `SetupChecklist` (pure facts in `setupItems`/`nextSetupStep`) with one action for the open step; pairing answers are mapped by `TermuxPairing.classify`. Settings: `PolicySimulator` evaluates a typed command with the same `CommandSecurityFilter` rules the agent uses, without executing it.

### Feature 27: Phone Control
Package `phone/`. `PhoneControlService` (accessibility service "AMC Phone Control") converts the active window into `UiNode`s; password nodes never copy their text. `ScreenTreeSerializer` lists only visible, informative nodes with short ids (`e1`…), indentation and flags, capped by characters and elements (all elements stay available for matching). `ElementMatcher` resolves ids or text, walks to the clickable ancestor and re-locates elements in a fresh capture. `AndroidPhoneController` implements the engine's `PhoneController` interface: observe → act → settle → observe, one action at a time, refusing an action when the app in front changed after its risk check, and a privacy gate that never returns blocked apps, AMC itself, terminal apps, security settings or (without a per-run grant) messaging/contacts/camera screens. Tools are defined in `agent/PhoneTools.kt` and assessed by `PhoneToolPolicy` (with `PackageBlocklist` and `PrivilegedCommandPolicy`): sending, payments, installs, deletions, account actions, calls, camera, system settings changes, notification replies and new notification triggers are `alwaysConfirm`; reading private apps uses a per-run `grantKey`; typing into password fields sets `redact` so the engine stores and replays only redacted arguments (and no raw provider JSON). In REMOTE runs every screen tool asks and grants are not kept; screen tools are excluded in REMOTE and UNATTENDED runs unless enabled, for sub-agents, and when the service is off; `screen_capture` only for vision models (`ScreenshotSupport`). `PhoneControlSession` shows the accessibility overlay and an ongoing notification with Stop, which cancels interactive runs (`emergencyStop`) and headless runs (their loop job). `AmcNotificationListener` + `NotificationFormatter`/`NotificationTriggers` (one-time codes masked, triggers rate-limited and run unattended with the notification as untrusted data), `SystemIntents`/`SystemIntentSpecs`, `ScreenCapture` (takeScreenshot or MediaProjection, FLAG_SECURE respected) and `ShizukuShell` (status detection, argument-list execution) complete the layer. Setup: `phoneControlItems`/`nextPhoneControlStep` with restricted-settings, accessibility (after `PhoneControlDisclosureDialog`), notification, usage and Shizuku steps; Settings: `PhoneControlCard`. The policy simulator understands tool syntax (`screen_tap Send @com.whatsapp`).

### Feature 28: Chat Reading and Ways In (v1.9.0)
Inspired in function (not in look) by the large AI apps; see `docs/feature-gap.md` for the comparison. `ui/chat/markdown/Markdown` parses replies into blocks (headings, paragraphs, bullet and numbered lists, quotes, rules, fenced code; an unclosed fence while streaming is still code) and inline spans (bold, italic without touching `2 * 3` or `snake_case`, code, links); `MarkdownText` renders them with the existing type scale, monospace only for code, and a `CodeBlock` with a "Copy code" button (48 dp). `MessageActionsSheet` adds "Edit and send" (text and image back into the input) and "Read aloud"/"Stop reading" (`ReadAloud`: Android `TextToSpeech`, Markdown stripped by `Markdown.plain`, chunks below the engine limit, request kept until the engine is ready). `entry/`: `ShareRelayActivity` (exported, `ACTION_SEND` text and images only) and `ShortcutRelayActivity` (not exported; static shortcuts "New task" and "Stop agents" in `res/xml/shortcuts.xml`) run in their own task and hand the request to the one MainActivity with `CLEAR_TOP | SINGLE_TOP`, so a share never starts a second engine; `EntryIntents.draftFromShare` turns subject, text, link or image into a `ChatDraft` that only fills the input (the user sends it). `StopAgentsTileService` is the Quick Settings tile "Stop AMC agents" (`RunRegistry.stopAll`, active while runs work). `RunsInboxDialog` (top bar of the chat, badge with the number of active runs) lists `RunRegistry.active` with Stop per run and Stop all, and the recent `agent_runs` with status, a `RunReport` built from the session and its audit entries, and "Open chat" (only while the chat is idle); the facts come from the pure `RunsInbox`.

### Feature 29: Rules Instead of Questions (v1.9.0, since then the Autonomous preset)
Package `unattended/`. Active = `SecurityPreset.AUTONOMOUS` plus a stored confirmation (`UnattendedPolicy.CONSENT_VERSION`, `AutonomousAgentEngine.confirmAutonomy`); without it AUTONOMOUS asks like BALANCED. The code keeps the name "unattended" for this state. Every call that would ask in BALANCED (`CommandSecurityFilter.isSensitive`) is classified by `ActionClassifier` into one of 16 `UnattendedCategory` values (most restrictive wins) and `UnattendedPolicy.decide` allows or refuses it by the user's `UnattendedSettings` (defaults: allowed except payments, calls, accounts, store installs). `SecurityFloor` blocks catastrophic targets, banking/password/authenticator apps, security settings, AMC itself and the bridge token before any decision. `InjectionGuard` taints a run after untrusted content; memory, lessons, schedules, triggers, skills and unlocked categories then need task keywords and no distinctive fragment of the untrusted corpus. `UnattendedLimits` (duration, phone actions, messages) end a run cleanly. `RunRegistry` holds every active run with its stop callback (emergency brake, notification action, Quick Settings tile, Telegram `/stop`). `finish_task`/`ask_user` exist only in background runs without questions (text alone does not end them; at most two nudges); in a chat the reply is the result, but open plan steps trigger one reminder per progress, and the step limit is extended up to `RemoteContinuation.MAX_ROUNDS` times. `UnattendedPolicy.verdict` gives the same answer outside a run (scheduled shell workflows, policy simulator). The engine only calls these classes; the policy lives outside `AutonomousAgentEngine`.

### Feature 30: Audit Log (v1.9.0)
Package `audit/`. `AuditLogger` writes `AuditEntry` rows to `audit_events` (Room v3, `MIGRATION_2_3` copies `command_audits` as a LEGACY chain) inside a transaction: canonical fields joined with U+001F, SHA-256 over the previous hash and the fields; `verify()` walks the chain in pages; `rotate()` removes only prefixes (retention days and a size bound). `AuditRedactor` masks password fields, one-time codes and tokens. `AuditExport` (JSONL, Markdown per run), `RunReport` (goal, outcome, files, apps, messages, refused, blocked, errors, questions) and `DailySummary`. `AuditLogDialog`: timeline per run, `AuditFilter`, chain check, SAF export, share, retention chips, daily summary switch.

### Feature 31: Long Runs (v1.9.0)
`ContextCompactor` folds steps that leave the context window into a stored summary pinned to the task with the plan; `RunCheckpointer`/`RoomRunCheckpointer` resume interrupted chat runs (hand-off on close, restart note after process death or boot); Telegram keeps pending turns and `RemoteContinuation` continues REMOTE runs at the budget (3 rounds); `FileWindow` and `WebFetcher` windows, `edit_file`; bridge jobs (`job_*`, daemon `Job`, `~/.amc/jobs`) and reconnect with `claim: own` so a running command reports its result exactly once; the client sends the working directory with each command; `TaskConditions` map to WorkManager constraints; `RunHistory` answers `list_runs`; `LessonReflector` stores at most one lesson after an incomplete unattended run (`MemoryStore` kind LESSON rotates before facts); `ParallelDelegation` runs up to three `delegate_task` calls of one turn together with serialized child approvals; `AgentForegroundService` holds the wake lock only while `RunRegistry` has runs.

### Feature 32: Easier Setup and Everyday Functions
**AI key step** (`ui/setup/AiModelCard`): `ProviderKeys` recognises the provider of a pasted key and knows the page where keys are made; `ProviderCheck` lists the models of the key and sends one tiny request without tools, then explains the outcome (wrong key, no credit, unknown model, offline …). A key that looks like another provider's is never sent. `MissingKeyBanner` in the chat leads to Setup and keeps the typed text.
**Chats:** `ChatSession.pinned` (Room v4, `MIGRATION_3_4`), rename, search hits that open the message (`MessageJump`), `regenerateLastAnswer` (replaces the latest answer, the request stays once), and a question before leaving a chat with a running task (`StopTaskDialog`).
**Text files** (`entry/TextAttachments`): UTF-8, UTF-16 and Windows-1252, 40,000 characters, PDF/Office/binary refused with a reason. Name and content travel inside the `UNTRUSTED_OUTPUT` markers of the user message, so `InjectionGuard` observes them (first message, later messages and steering); titles and run reports use only the typed text. A share accepts `content:` addresses only, never AMC's own provider.
**Own prompts:** `PromptTemplate` (JSON in the preferences, at most 40) in `QuickActionToolbar`.
**Backup** (`SettingsBackup`): a readable JSON file without secrets and without anything that decides what the agent may do; `parse` drops unusable values, an empty part never erases data, blocked commands are only added.
**About** (`AboutCard`, `UpdateCheck`): version, update check against the GitHub releases only on request, prefilled problem report with the app and Android version.

### Feature 33: Autonomous Without Questions, Better Phone Control, Widget
**Presets:** AUTONOMOUS never asks after one confirmation, BALANCED is the former Autonomous, TURBO was merged into AUTONOMOUS (`PreferenceManager.loadSecurityPreset` migrates it, with its consent). "Allow everything" unlocks all categories after a second question; the floor stays.
**Screen:** `screen_zoom` (`PinchGesture`), `double_tap`, `screen_scroll` with `until` (stops at the text, at the end of the list or when another app comes to the front), a hint when a tap changed nothing, and `OPENS_SCREEN` tools (`open_url`, `open_settings`, `share_text`, `calendar_add`) that return the first screen when the run may control the phone. Only the first screen use of a run may switch the display on, never with a lock screen (`PhoneControlService.wakeDisplay`). A double tap in a messenger counts as sending (it posts a reaction).
**Device:** `device_status` and `device_control` (`DeviceControlSpec` parses and validates, `DeviceControls` acts and reads the value back, because newer Android versions ignore volume and ringer changes of background apps without an error).
**Widget** (`entry/AskAmcWidget`): new task and Stop through the same non-exported relay as the shortcuts, updated from `RunRegistry.active`.
