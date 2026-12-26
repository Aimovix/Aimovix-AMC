# AMC privacy notice

_Version 4. This document is not legal advice._

## 1. Who is responsible

AMC is a private, non-commercial open-source hobby project published as **Aimovix** on GitHub. There is no company and no income. Contact: [GitHub issues](https://github.com/Aimovix/Aimovix-AMC/issues) (do not post personal data or API keys there).

The developers do not receive any of your data: AMC has no servers of its own. For processing inside the app on your device you are in control. For data you send to an AI provider, that provider is responsible under its own privacy policy.

## 2. Data stored on your device

| Data | Purpose | Where | How to delete |
| --- | --- | --- | --- |
| Chats, tool output, audit log | Conversation history, traceability; the audit log records every agent action (time, run, trigger, tool, redacted arguments, decision and rule, short result) chained by hashes so changes are visible | App database (private app storage) | Delete chats in the app; the audit log is kept for 30, 90 (default) or 365 days as you choose, older entries are removed automatically; uninstall removes everything |
| Long-term memory (`MEMORY.md`) | Facts the agent should remember | Private app storage | Settings → Autonomy → Memory → Clear all |
| API keys, bridge token, settings | Connecting to services | Encrypted preferences (Android Keystore, AES-256) | Remove in Settings, or uninstall |
| Scheduled tasks | Background runs you or the agent scheduled | Android WorkManager | Settings → Autonomy, or uninstall |
| Skill files (`~/.amc/skills`) | Reusable instructions | Termux home directory | Delete the files in Termux |
| Persona (`SOUL.md`) | Your standing instructions for the agent | Private app storage | Settings → Autonomy → Persona (empty and save), or uninstall |
| Telegram bot token, paired accounts, chat-to-session mapping | Optional Telegram channel | Encrypted preferences | Settings → Channels (remove accounts, switch off), or uninstall |
| Phone control settings: blocked and released apps, notification triggers, Telegram/background switches | Optional phone control | Encrypted preferences | Settings → Phone control, or uninstall |

Phone control does not store screen contents, screenshots or notifications by itself. They become part of the chat (and, shortened, of the audit log) only when a tool returns them to the agent. Password fields are never read, and typed passwords are not stored in the chat or audit log. One-time codes in notifications are hidden before the agent sees them.

Android app backups are disabled for AMC (`allowBackup=false`). *Settings → Backup* writes models, limits, prompts, persona, memory and blocked commands to a file you choose; it is not encrypted and contains no API keys or tokens. AMC contains no analytics, crash reporting, advertising or tracking SDKs.

## 3. Data sent to third parties

- **AI provider you configure** (e.g. Google Gemini, OpenAI, Anthropic, Groq, OpenRouter): your messages, attached images and files, the agent's memory, the system prompt and the output of tools the agent runs. Tool output can contain file contents and, if the agent reads them (with your confirmation, or under your Autonomous rules), messages, contacts, call logs, photos or your location. With **Phone control** it can also contain the text of the screen, screenshots and notifications. Processing is governed by the provider's terms and privacy policy and may take place outside the EU/EEA. Using a **local model** keeps this data on your device. When you tap *Test* or *Save and test*, AMC asks the provider which models your key may use and sends one very short test message.
- **Websites** the agent opens with `web_fetch` or `curl` receive ordinary requests from your phone, including your IP address.
- **GitHub** receives a request with your IP address only when you tap *Check for updates*. *Report a problem* opens a GitHub page with the AMC and Android version filled in; you decide whether to send it.
- **DuckDuckGo** receives the search terms of the `web_search` tool and your IP address.
- **Apps you let the agent operate** receive taps and typed text as if you entered them. Replies sent through notifications go to the app that showed the notification.
- **Telegram** (only if you enable the Telegram channel): messages you send to your bot, the agent's replies, approval requests and files the agent sends you are transmitted through Telegram's servers and processed under Telegram's privacy policy, possibly outside the EU/EEA. Only Telegram accounts you pair with a one-time code can talk to the agent.
- **Text-to-speech engine** (only when you use *Read aloud*): the reply's text goes to the speech engine installed on your phone; depending on that engine it may be processed by its provider.
- **Shared content**: text, links, images or text files you share to AMC from other apps only fill the chat input; they reach your AI provider only when you send them.
- **Termux bridge**: runs only on your phone (`127.0.0.1`) and requires a token. No data leaves the device through it.

## 4. Other people's data

Messages, contacts, call logs, photos and recordings contain personal data of other people; so can the screen of a messaging app and your notifications. AMC asks for your confirmation before reading or creating such data (for messaging and contacts apps once per app and task, for sending every time; in the app, or through buttons in your paired Telegram chat), also in background runs. The exception is the **Autonomous** preset: after you confirmed it once, nothing asks, and the rules you set there decide (reading, notifications and sending messages are allowed by default; you can switch each off). You are responsible for having a legal basis (for example their consent) when you process it beyond purely personal or household purposes.

## 5. Permissions

Internet (AI provider, websites), notifications (results and approval requests), microphone (only for voice input, when you start it), foreground service and wake lock (keep the agent running while it works, and keep the optional Telegram channel connected), start after boot (restart the Telegram channel if you enabled it), battery optimization request (reliable background operation). Optional, only when you enable them: accessibility service "AMC Phone Control" (read the screen and operate apps, screenshots on Android 11+), notification access (read, open, answer and dismiss notifications), usage access (screen time), screen capture on Android 8–10 (Android asks each time), Shizuku (ADB-level commands). Always declared: seeing installed apps (to open apps by name) and setting alarms. Termux and Termux:API hold their own Android permissions, which you grant separately.

## 6. Your rights

Because the developers do not hold your data, requests about data held by an AI provider must be sent to that provider. Under the GDPR you have the right of access, rectification, erasure, restriction, data portability and objection, and the right to lodge a complaint with a supervisory authority.

## 7. Changes

If this notice changes materially, AMC asks you to accept the new version.
