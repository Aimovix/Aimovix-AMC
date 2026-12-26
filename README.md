# AMC — AI Mobile Center by Aimovix

AMC is a native Android app that connects an AI assistant to a local Termux environment. Ask it to inspect the device, work with files, run scripts, or use supported Termux:API features. With **Phone control** it can also operate apps on the screen, look at screenshots and answer notifications, visibly and stoppable. The interface, built-in prompts, logs, examples, and documentation are in English.

**Status: experimental.** AMC can execute commands with Termux's permissions. Its command filter reduces accidental execution; it is not a sandbox or a guarantee against prompt injection. Review commands before granting access to private data or device features.

> **Signing migration:** earlier repository revisions included a release keystore and its passwords. That identity must be treated as compromised. This revision removes it and uses external signing configuration. See [SECURITY.md](SECURITY.md) before distributing an APK or upgrading an existing installation.

## Quick start

### 1. Build or obtain an APK

The CI workflow builds a debug APK for testing. Download `aimovix-debug-apk` from a successful [Actions run](https://github.com/Aimovix/Aimovix-AMC/actions), or build locally:

```bash
cd android
./gradlew assembleDebug
```

Debug builds use the standard local debug signing key. They are development artifacts, not production releases. Older [release assets](https://github.com/Aimovix/Aimovix-AMC/releases) do not automatically include the changes on the current branch.

### 2. Install Termux and Termux:API

Install [Termux](https://f-droid.org/packages/com.termux/) and [Termux:API](https://f-droid.org/packages/com.termux.api/) from F-Droid. Use the same installation source for both. Grant only the Android permissions needed for your tasks.

### 3. Install the bridge

Run this in Termux after reviewing the setup script:

```bash
curl --fail --show-error --location \
  https://raw.githubusercontent.com/Aimovix/Aimovix-AMC/main/termux-bridge/setup.sh \
  -o setup-amc.sh
less setup-amc.sh
bash setup-amc.sh
```

The installer downloads from `main` by default. To pin a specific release tag or branch:

```bash
AMC_REF=v1.9.0 bash setup-amc.sh
```

To test a development branch with local files, clone that branch and run its local installer:

```bash
git clone --branch <branch-name> https://github.com/Aimovix/Aimovix-AMC.git
bash Aimovix-AMC/termux-bridge/setup.sh
```

Setup installs Python, Git, curl, jq, Termux:API tools, the pinned Python dependency, and the `amc` service manager. The bridge listens only on `127.0.0.1:8765`.

### 4. Pair the app

Open **AMC → Setup**. A live checklist shows what is left: install Termux and Termux:API, allow AMC to run commands in Termux, let Termux run in the background, then pair. On a new phone the last step shows one line to paste into Termux (**Copy and open Termux**): it allows AMC and installs the bridge if it is missing. Come back to AMC and it pairs by itself: AMC asks Termux (through Termux's official `RUN_COMMAND` interface) to start the bridge and hand over the token. From then on AMC also restarts the bridge by itself whenever it is not reachable (app, background tasks and the Telegram channel).

The installer enables `allow-external-apps = true` in `~/.termux/termux.properties`, which `RUN_COMMAND` requires (opt out with `AMC_ALLOW_EXTERNAL_APPS=0`). Only apps you grant the Termux "Run commands in Termux environment" permission can use it. Termux ignores every `RUN_COMMAND` until this is set and shows an error such as "RunCommandService requires `allow-external-apps` property to be set to `true`". AMC therefore asks for the line first, and after a refusal it does not retry on its own. To set it by hand:

```bash
mkdir -p ~/.termux; sed -i '/^[[:space:]]*allow-external-apps/d' ~/.termux/termux.properties 2>/dev/null
printf '\nallow-external-apps = true\n' >> ~/.termux/termux.properties; termux-reload-settings
```

Manual pairing still works:

```bash
amc token
```

Enter that token in **AMC → Setup → Step 4**, then select **Connect now**. Authentication is mandatory for every connection, including other apps on the same phone. Keep the token private. It is not printed in daemon logs or ordinary status output.

### 5. Configure an AI provider

Open **AMC → Setup → AI model**: choose a provider, tap **Get a key** to open the page where that provider hands out keys, paste the key and tap **Save and test**. AMC says in plain words whether the key works, what to do if it does not, and which models it can use. This step works before Termux is connected. More options (server address, fallback model) are in **Settings**. You can switch models from the chat toolbar. For local inference, configure an OpenAI-compatible server at `http://127.0.0.1:8080/v1`.

Model suggestions are editable examples, not a live availability catalog. Check your provider account for supported models and pricing. A model must support the features used by your task, such as images or tool calls.

## Autonomous agent

AMC works like a self-hosted personal agent in the spirit of OpenClaw or OpenCrabs, but entirely on your phone: give it a goal and it plans, acts, checks the results and keeps going until the task is done. You can reach it in the app or, through the optional Telegram channel, from anywhere.

- **Agent loop:** the model calls tools, reads the results, recovers from errors (installing missing packages, trying a different approach) and finishes with a summary. The step budget is configurable (**Settings → Autonomy**, 5–100 steps, default 30). After repeated failures the agent is told to rethink its approach; real loops are stopped.
- **Tools:** `execute_command` (Termux shell and Termux:API, optional timeout up to 30 minutes), `read_file` (large files in line windows with the next offset), `write_file`, `edit_file` (replaces exactly one passage and refuses ambiguous edits), `job_start` / `job_status` / `job_stop` (long processes such as builds or servers run detached with a log file and survive reconnects), `web_search` (DuckDuckGo, no API key), `web_fetch` (native HTTP, HTML converted to text, long pages in windows), `remember` / `forget` (long-term memory), `search_history` (earlier conversations), `delegate_task` (sub-agents), `send_file` (deliver files to you), `update_plan` (live checklist in the chat), `notify_user` (Android notification), `schedule_task` (optionally only on Wi-Fi, while charging or when the battery is not low) / `list_scheduled_tasks` / `cancel_scheduled_task`, and `list_runs` (recent runs with status and outcome). In background runs of the Autonomous preset also `finish_task` (ends the task with an honest status: done, partial or blocked) and `ask_user` (records a question for the report; the agent then decides itself). With phone control also the screen, notification and system tools described in [Phone control](#phone-control).
- **Sub-agents:** for research or long multi-file work the agent hands a self-contained sub-task to a sub-agent with a fresh context and gets back its report. Up to three sub-tasks of one step run side by side. The sub-agents' steps appear in the tool card, their approvals are forwarded to you one at a time, and they cannot delegate further.
- **Long runs stay on track:** steps that no longer fit into the model's context are summarized together with the current plan and kept with the task, also across continuations and restarts. A chat task keeps working in the background when you close the app and continues after a restart or reboot.
- **Persona (SOUL.md):** in **Settings → Autonomy → Persona & standing instructions** you describe who the agent should be and how it should work for you (name, tone, language, defaults, things to always or never do). It applies everywhere and never overrides the security and legal rules.
- **Long-term memory:** the agent saves stable facts about you (name, preferences, devices, recurring tasks) and sees them in every new conversation. View, edit or clear it in **Settings → Autonomy**. Secrets are never meant to be stored there. After an unattended task that failed or ended incomplete, the agent may add one short lesson ("Problem … Cause … Works …"); lessons are marked `[lesson]`, at most 12 are kept, and they make room before any fact does.
- **Scheduled agent tasks:** ask, for example, *"Remind me every day at 8 to take my medication"* or *"Check the weather every two hours and tell me if it will rain"*. The agent schedules itself; each background run gets its own chat session and ends with a notification.
- **Background tasks keep going:** when a background task reaches an action that needs your approval (never in Autonomous), it pauses and asks you (notification with Approve / Reject, which needs an unlocked phone; the list under **Settings → Autonomy**; or Telegram buttons). After your answer the task continues in the same chat; only the exact action you approved runs, once. A task whose step or time budget runs out continues in a new background run (up to 6 runs per task), a task interrupted by a restart or reboot continues where it stopped, provider errors (rate limits, outages) are retried with backoff before the fallback model, and a dropped Termux bridge is restarted mid-task.
- **Telegram tasks keep going:** a Telegram task that uses up its step or time budget continues on its own in the same chat (up to three more rounds) and tells you so.
- **Heartbeat:** optional periodic check-in (15 minutes to 12 hours). The agent works through your checklist and only notifies you when something needs attention; quiet runs leave no trace.
- **Skills:** reusable how-to files in `~/.amc/skills/` (created by the installer), either `<name>.md` or `<name>/SKILL.md` with `name:` and `description:` front matter (the Agent Skills format used by OpenClaw). Every run starts with a list of the installed skills and their descriptions; the agent reads a matching skill before following it and writes new ones after solving something it is likely to need again. Treat downloaded skills like scripts: read them before use.
- **Steering:** you can keep typing while the agent works; the message is queued and picked up before its next step.
- **Your language:** the agent answers in the language you write in, and voice input uses your device language.

## Autonomous: no questions

The security preset **Autonomous** never asks for permission: not in the chat, not in the background, not in Telegram. You confirm that once in a dialog that lists what will be allowed, what will be refused and what is never done; both answers are equally large. Until you confirm it, sensitive actions still ask as in **Balanced**.

- **Rules instead of questions:** a rule per kind of action decides. Allowed actions run and are logged; refused ones are logged, the agent gets a short hint ("not done, do not retry, do the rest, mention it") and keeps working.
- **Allowed by default:** deleting files, stopping processes, installing packages, camera and microphone, location, system settings (except security), operating apps, deleting in apps, notifications, sending messages, reading private data, advanced shell.
- **Refused by default, can be allowed:** payments and purchases, phone calls, accounts and logins, app installs from stores. Change each category in **Settings → Security Preset**, or tap **Allow everything**.
- **Never done (fixed floor):** catastrophic shell targets (root, home, storage root), banking, password and authenticator apps, Android security settings, AMC itself (its app, permissions, data, persona) and the bridge token.
- **Works to the end:** in the chat the agent goes on past the step limit (up to three more rounds) and continues while steps of its plan are open, instead of waiting for "continue".
- **Prompt-injection guard:** content from web pages, files, screens, notifications and downloads is data. After the agent read such content, memory entries, schedules, triggers, skills and categories you unlocked are only used when your task asks for them and the content does not come from the untrusted data.
- **Limits per run** (optional): maximum duration (default 6 h), screen actions (300) and messages sent (20). A run that reaches a limit ends cleanly.
- **Emergency stop:** the Stop button in the chat, *Stop all agents* in the AMC notification, the home screen widget, the Quick Settings tile, the phone-control banner and `/stop` in Telegram stop every run.
- **Run report:** background runs end with the goal, the result (done, partly done, blocked), changed files, operated apps, sent messages, refused and blocked actions with reasons, errors and the questions the agent decided itself, as a notification and, when connected, in Telegram. In the chat the report appears only when a rule decided something. An optional daily summary collects the day.

Operating apps from Telegram and in background tasks keeps its own switches (**Settings → Phone control**, off by default). The former preset *Unattended (Turbo)* is now part of Autonomous; what Autonomous did before is now called **Balanced**.

## Audit log

Every tool call — shell, files, web, memory, scheduling, sub-agents, phone control — is written to a tamper-evident audit log: time, run, session, trigger (you, schedule, heartbeat, notification trigger, Telegram, sub-agent, continuation), tool, app, redacted arguments (password fields, one-time codes and tokens are masked), the decision (allowed, auto-allowed, auto-denied, blocked, approved, rejected …) with rule and reason, a result summary, duration and exit code. Entries are chained with SHA-256; **Settings → Security Preset → Audit log** checks the chain, shows a timeline per run with filters, exports JSONL and shares a Markdown report. The agent has no tool to read or change the log. Keep entries for 30, 90 (default) or 365 days; the log is also bounded in size.

## Phone control

Phone control lets the agent use apps the way you do. It is off until you switch it on in **AMC → Setup → Phone control**; each step has one button that opens the right system page.

1. **Android 13 and later:** AMC comes from GitHub, not from an app store, so Android blocks accessibility and notification access until you allow it. Open **App info → ⋮ (top right) → Allow restricted settings** (the checklist opens App info for you).
2. **Turn on AMC Phone Control** (accessibility service). AMC first shows what the service reads and does; then switch it on in Android's accessibility settings.
3. **Allow notification access.**
4. Optional: **usage access** (screen time) and **Shizuku** (ADB rights without root).

What the agent can then do:

- **Screen:** `screen_read` (the app in front as a compact element list with ids; password fields never show their content), `screen_tap` (by id or text, coordinates as fallback, long press, double tap), `screen_type` (optionally with Enter), `screen_scroll` (also until a text appears), `screen_zoom` (pinch in or out), `screen_swipe`, `screen_global` (Back, Home, Recents, notifications, quick settings), `open_app`, `apps_list` and `wait_for`. Every action returns the new screen so the agent can verify it.
- **Screenshots:** `screen_capture` for vision models (Android 11+ through the accessibility service, Android 8–10 through screen capture with Android's consent). Protected windows give no image. Offered only when the model accepts images.
- **Notifications:** `notifications_list`, `notification_open`, `notification_reply`, `notification_dismiss`, and `notification_trigger` ("when a notification from app X arrives, run task Y" in the background). One-time codes are hidden.
- **System features:** `set_alarm` (alarm or timer), `calendar_add` (prefilled event you save), `share_text`, `open_url`, `open_settings`, `clipboard` and `usage_stats`. `device_status` tells battery, network, storage, volume, ringer and display; `device_control` changes the volume, the ringer mode, media playback and the flashlight without opening an app.
- **Display off:** the first screen action of a task may switch the display on, but only when no lock screen is in the way.
- **Shizuku (optional):** `privileged_shell` with `input`, `pm`, `settings`, `dumpsys`, `screencap` or `am`, as plain arguments, always high risk.

Safety rules:

- While the agent operates the phone, an **"AMC is in control"** banner with a **Stop** button and an ongoing notification with **Stop** are visible. Stop ends the task at once.
- **Asks first (in Autonomous your rules decide instead):** sending messages (also by tapping "Send" in WhatsApp and similar apps), payments and purchases, installing or uninstalling apps, deleting data, logins and accounts, calls, the camera, and changes in system settings. Reading messaging or contacts apps asks once per app and task.
- **Blocked by default:** banking and payment apps, password managers, authenticator apps, Google Play payment dialogs and security settings pages (plus apps with such names). Edit the list in **Settings → Phone control**; released apps are your responsibility.
- **Never:** unlocking or bypassing the lock screen, operating AMC itself, or typing into terminal apps.
- **Telegram and background tasks:** screen control is off by default (switches in **Settings → Phone control**). In Telegram every screen action then asks with a button (except in Autonomous), and screenshots are only sent to the chat when you ask.
- Every action is in the audit log; typed passwords are never stored.

## Remote control via Telegram

Talk to the agent on your phone from any device, like OpenClaw's messaging gateways, without running a server:

1. In Telegram, open **@BotFather**, send `/newbot` and copy the bot token.
2. In **AMC → Settings → Channels**, paste the token and select **Check & save**, then switch the **Telegram channel** on.
3. Select **Pair account** and send the shown `/pair CODE` to your bot (or use **Open in Telegram**). Codes are single-use, valid for 15 minutes and expire after 5 wrong attempts.

Then just write to your bot, for example *"How full is my storage?"* or *"Take a photo and send it to me"*. You can send photos with a question, add instructions while the agent works, and use `/new` (new conversation), `/stop` (stop the task), `/status` and `/unpair`. Each Telegram chat continues its own AMC session, visible in the app.

- Only paired Telegram accounts in private chats can reach the agent; group messages and strangers are ignored (strangers get a short pairing hint). The phone notifies you whenever an account is paired.
- Actions that need approval arrive as ✅/❌ buttons. No answer within 10 minutes counts as rejected. Your security preset applies exactly as in the app.
- **Send results to Telegram** (off by default): results of background tasks, agent notifications and the approval questions of paused background tasks also go to your paired accounts, with ✅/❌ buttons that let the task continue.
- The channel runs in a foreground service and restarts after a reboot when it is enabled. For reliable delivery while the phone sleeps, set **Android Settings → Apps → AMC → Battery** to **Unrestricted**.
- Messages, replies, approval requests and files pass through Telegram's servers. Use the in-app chat for anything you would not send through Telegram, and keep the bot token secret (anyone with it can read your bot's messages, but only paired accounts can control the agent).

## Using AMC

- **Chat:** submit a task, attach an image or a text file (code, logs, CSV, notes; up to 40,000 characters, no PDF or Office files), or tap a quick action or example: it fills the input, so you can change it before you send. Replies are formatted (headings, lists, links, code); every code block has its own **Copy code** button. Press and hold a message to copy it, **edit and send** it again, send it again unchanged, **save it as a prompt**, **regenerate** the latest answer, or have a reply **read aloud** (the phone's text-to-speech, no network). Press and hold a tool's line to copy its command.
- **Your own prompts:** **+** in the quick action bar saves a prompt under a name; tap it to fill the input, press and hold it to edit or delete it.
- **Share to AMC:** in any app, choose *Share → Ask AMC* for a link, text, photo or text file. It lands in the chat input of the running AMC; you add what to do with it and send it. Nothing shared runs on its own.
- **Shortcuts and tile:** press and hold the AMC icon for **New task** and **Stop agents**; add the Quick Settings tile **Stop AMC agents** to stop every agent run from anywhere.
- **Home screen widget:** add **Ask AMC** from your launcher's widget list: one tap starts a new task, and while agents work it shows how many and a Stop button.
- **Agent runs:** the list icon in the chat's top bar (with the number of running agents) shows what works right now — chat, background tasks, Telegram, sub-agents — with **Stop** for each, and the recent background runs with their status, their **Report** and **Open chat**.
- **Chats drawer:** pin a chat to the top, rename, export or delete it from its menu, or swipe it to the left to delete it (undo is available for a few seconds). Search covers titles and messages; tapping a hit opens the chat at that message. If a task is running, AMC asks before you leave its chat.
- **Backup:** **Settings → Backup** saves models, limits, your prompts, persona, memory and blocked commands to a file and restores them, for example on a new phone. API keys, tokens and server addresses are not in it, and a file can never change the security settings. The file is not encrypted; restore only files you saved yourself.
- **Updates and problems:** **Settings → About AMC** shows the version, checks GitHub for a newer release when you tap it, and opens a prepared problem report.
- **Try a command:** in **Settings**, type a command or tap an example to see how each security mode would treat it. Phone actions use tool syntax, for example `screen_tap Send @com.whatsapp` or `open_app Sparkasse`. Nothing runs there.
- **Security presets:** choose between **Autonomous** (default; never asks once you confirmed it, see [Autonomous](#autonomous-no-questions)), **Balanced** (routine work runs on its own, while SMS, calls, camera, location, clipboard, deleting files and killing processes ask first), **Supervised** (every action needs approval), **Full machine** (manual review for commands, full device file access), and **Custom** (granular control with strict mode, custom allowlists, and blocklists). Background runs can never approve themselves: outside Autonomous, actions that need approval wait for you.
- **Strict mode:** available in Custom preset; requires approval for every agent command, even operations covered by a custom allowlist.
- **Emergency stop:** requests cancellation through the active bridge connection. The bridge handles controls while commands run and terminates the command's process group. The UI reports a request rather than claiming immediate completion.
- **Terminal:** manually enter commands and use `CTRL-C` to interrupt them. Commands entered here are direct user actions; the catastrophic blocklist still applies.
- **Sessions:** create, search, switch, and export chats as Markdown or JSON. User-authored history and existing generated content are preserved as entered.
- **Artifacts:** view supported images, text, code, Markdown, and HTML. Script execution returns to the agent flow for review.
- **Voice input:** uses the device language for speech recognition when the device's recognition service supports it.

## Providers and local inference

| Provider | Connection | Notes |
| --- | --- | --- |
| Google Gemini | Gemini API | Streaming and function calls |
| OpenAI | Chat Completions API | Streaming, tool calls, and compatible image models |
| Anthropic Claude | Messages API | Streaming, tool use, image inputs, prompt caching of the system prompt and tools |
| Groq | OpenAI-compatible API | Model capabilities vary |
| OpenRouter | OpenAI-compatible API | Model and provider capabilities vary |
| Local server | OpenAI-compatible HTTP endpoint on loopback | Requires a separately running inference server |

An optional secondary provider can handle retryable failures such as rate limits and server errors. Token counts and cost estimates are informational; provider billing is authoritative.

**Local AI with one tap:** in **Settings → Local AI** tap **Set up local AI**. AMC picks the model that fits the phone, Termux downloads it in the background (a progress bar shows size, speed and time left, also in a notification with **Cancel**), then AMC starts `llama-server`, tests speed and tool calls, and makes it the active model with your cloud model as fallback. You can leave the screen or the app; after a lost connection, a killed app or a restart the setup continues where it stopped and the download resumes. If the bridge in Termux is too old, the card offers **Update bridge**, which runs the AMC installer in Termux.

To install and run a local model by hand from Termux:

```bash
bash ~/.termux_agent/local_model_manager.sh
```

The model manager downloads a GGUF model and starts `llama-server` on loopback port 8080. Downloads require internet access and storage; inference can run locally after installation. Memory and performance depend on the device and model.

## Background operation

Set **Android Settings → Apps → Termux → Battery** and **Apps → AMC → Battery** to **Unrestricted** or **Not optimized** (the setup checklist offers both), and allow notifications. On Android 12 and later, the optional phone control step "Stop Android from killing Termux processes" switches off the phantom process killer through Shizuku or shows the ADB command. Leave Termux running in the background rather than exiting or force-stopping it.

The service uses a wake lock, a notification, and startup hooks. These improve reliability but cannot guarantee that Android or manufacturer-specific limits will keep a process alive. Termux:Boot must be installed separately if you want startup after a device reboot.

```bash
amc start       # Start the bridge
amc stop        # Stop the service and active connection tasks
amc restart     # Restart the bridge
amc status      # Show service status without revealing the token
amc token       # Display the private pairing token explicitly
amc logs        # Follow daemon logs
amc boost       # Open background settings and restart the service
amc autostart   # Configure shell and Termux:Boot hooks
amc run         # Run in the foreground
```

### Scheduled work

**WorkManager** supports one-time and recurring command jobs with network and charging constraints. Before execution, a worker loads the stored security rules, checks whether approval is required, waits for authenticated connection, and releases the connection when finished. Jobs needing approval are rejected with a notification; they cannot silently approve themselves.

**Termux crontab** is a separate, manually managed scheduler. Synchronizing a crontab installs the user's supplied schedule. Cron commands subsequently run outside AMC's interactive approval flow and are not stopped by the chat's emergency-stop control. Inspect every entry before syncing, and remove entries explicitly when no longer needed.

## Legal

On first launch AMC shows its terms of use, disclaimer and privacy notice (English and German); the app can only be used after all three confirmations are ticked, and the texts can be reread in **Settings → Legal & privacy**. Raising `LegalTexts.VERSION` asks every user to accept a changed version.

- Actions that involve other people or cost money (sending SMS or messages in any app, phone calls, reading messages, contacts or call logs, camera photos, microphone recordings, payments) require your confirmation, also with Custom allowlists (in the app, or with buttons in your paired Telegram chat); background runs pause, ask you, and continue only after you approved that exact action. The one exception is **Autonomous**: once you confirmed it, the rules you set there decide instead.
- The agent's system prompt refuses clearly illegal tasks (spam, harassment, covert surveillance, unauthorized access, piracy) and treats other people's data as personal data.
- Documents: [terms](docs/legal/TERMS.md) ([German](docs/legal/TERMS.de.md)), [privacy notice](docs/legal/PRIVACY.md) ([German](docs/legal/PRIVACY.de.md)), [third-party notices](docs/legal/THIRD_PARTY_NOTICES.md), and a note on when a German imprint is required.
- AMC is a private, non-commercial open-source hobby project with no income. It is not affiliated with or endorsed by any AI provider or by Termux. Contact: GitHub issues.
- License: [MIT](LICENSE). The software is provided "as is", without warranty.
- These texts are not legal advice. If the project ever earns money (sales, ads, sponsorships), revisit the imprint note in [IMPRESSUM.de.md](docs/legal/IMPRESSUM.de.md).

## Security boundaries

- The bridge is device-local, requires a token, and rejects browser origins.
- Each connection has its own working directory, execution task, and process reference.
- Commands have a server-side timeout. Disconnecting the client cancels that connection's active task.
- Known catastrophic command patterns are blocked. The filter conservatively classifies unknown commands and shell composition as high risk.
- Custom allowlist patterns must match the entire recognized command. They cannot bypass high-risk or catastrophic classification, strict mode, or step-by-step mode.
- API keys and tokens use `EncryptedSharedPreferences`. If encrypted storage cannot initialize, the app shows a recovery screen instead of writing plaintext credentials.
- Legacy plaintext preference values are cleared only after a successful encrypted migration.
- Android backup is disabled for the app.
- External provider connections use HTTPS; cleartext connections are limited by the Android network configuration to approved local endpoints.
- Untrusted tool output (shell, files, web pages, search results, sub-agent reports) is marked for the model. These markers and prompt instructions are precautions, not an isolation mechanism. In Autonomous the injection guard additionally keeps untrusted content from creating memory entries, lessons, schedules, triggers or skills.
- The fixed floor of Autonomous (catastrophic targets, banking/password/authenticator apps, security settings, AMC itself, the bridge token) cannot be unlocked; the bridge token cannot be read or changed by the agent in any mode.
- Every tool call is in a SHA-256-chained audit log the agent cannot read or change.
- Phone control: every screen, notification, intent and Shizuku action goes through `PhoneToolPolicy` (the same approval rules as shell commands, shown in the policy simulator). Blocked apps, AMC itself, terminal apps, security settings and the lock screen are never operated, and the screen after an action is only returned when the run may read that app.
- The Telegram channel only serves Telegram accounts paired with a one-time code, only in private chats. The bot token and paired accounts are stored in encrypted preferences. Approvals from Telegram are bound to the chat they were sent to and ignored from other accounts.

Once a command is approved, it runs with Termux's permissions. Programs may start detached jobs or change their own process groups. Review arbitrary scripts carefully; process cancellation cannot undo an SMS, file change, network request, or other completed effect. See [SECURITY.md](SECURITY.md) for signing and credential recovery.

## Development

Requirements: Android SDK Platform 35, a compatible Android Studio installation, and JDK 21 for the repository's CI configuration. The Gradle wrapper is included. The app targets Android 8.0 (API 26) and later.

```bash
cd android
./gradlew testDebugUnitTest assembleDebug --no-daemon
```

Bridge integration tests run on Linux with Python 3.10 or later:

```bash
python -m pip install -r termux-bridge/requirements.txt
python -m unittest discover -s termux-bridge -p 'test_*.py' -v
bash -n termux-bridge/setup.sh termux-bridge/amc termux-bridge/local_model_manager.sh
```

The GitHub Actions workflow runs Android unit tests, builds the debug APK, runs bridge integration tests, and checks shell syntax. Bridge tests cover authentication, browser-origin rejection, controls during execution, timeouts, disconnect cleanup, connection isolation, and large streamed output.

### Release signing

Create and protect a **new** signing identity outside the repository. Supply:

```text
AMC_KEYSTORE_FILE       Absolute path to your private keystore
AMC_KEYSTORE_PASSWORD   Keystore password
AMC_KEY_ALIAS          Signing key alias
AMC_KEY_PASSWORD       Signing key password
```

Then run `./gradlew assembleRelease` from `android/`. Without all four values, the release build is unsigned. Never distribute an unsigned build as an installable release, commit credentials, or reuse the exposed historical key. Debug builds always use the standard debug identity.

Changing a signing identity affects upgrades. Follow the migration guidance in [SECURITY.md](SECURITY.md) before replacing an installed app or publishing a release.

## Project layout

```text
.github/workflows/             Android and bridge CI
android/app/src/main/
  java/com/agent/mobile/
    agent/                     Agent loop, tools, prompts, memory, persona, skills index
    channel/                   Telegram channel gateway, foreground service, boot receiver
    phone/                     Phone control: accessibility service, screen tree, risk policy,
                               block list, notifications, screenshots, intents, Shizuku
    data/                      Models, networking, repositories, storage
    security/                  Command assessment and approval policy
    service/                   Foreground service and WorkManager
    ui/                        Chat, terminal, setup, settings, components
  res/                         Android resources and network policy
android/app/src/test/          Kotlin unit and integration tests
termux-bridge/                 Python bridge, integration tests, CLI, setup
SECURITY.md                    Boundaries, signing migration, recovery
```
