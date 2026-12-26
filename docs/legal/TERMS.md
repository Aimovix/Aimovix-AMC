# AMC terms of use and disclaimer

_Version 5. Shown in the app on first launch (Settings → Legal & privacy). Not legal advice._

## 1. What AMC is

AMC is a private, non-commercial open-source hobby project (no company, no income). It is experimental software that lets an AI model operate your phone through Termux: it can run commands, read and write files, open websites, send notifications and schedule its own background tasks. If you turn on Phone control, it can also read the screen and operate apps, and read, open and answer notifications (see section 7). AI models make mistakes. The agent can misunderstand you, act on wrong assumptions or be manipulated by content it reads (prompt injection). Do not use AMC for medical, legal, financial or safety-critical decisions, and never as a replacement for emergency services.

## 2. Your responsibility

You decide which security mode, permissions and tasks you give the agent, and you are responsible for everything it does on your device and with your accounts. This includes costs (mobile charges for SMS and calls, data usage, fees of your AI provider) and any data loss. Review approval requests carefully, keep backups of important data, and prefer the Supervised mode when you are unsure.

## 3. Lawful use only

You may only use AMC in compliance with applicable law and the rights of others. In particular, do not use it to: send spam or unsolicited messages, harass or deceive anyone, monitor, track, photograph or record other people without their consent, access systems or accounts without authorization, infringe copyrights or trademarks, or collect data from websites against their terms. Messages, calls, contacts, photos and recordings involve other people's personal data: you need a legal basis or their consent. For these actions AMC asks for your confirmation (in the app or, if you set up the Telegram channel, with buttons in your paired Telegram chat), unless you turned on Autonomous and allow them there (see section 8).

## 4. Third-party services

AMC connects to services you choose and configure yourself (e.g. Google Gemini, OpenAI, Anthropic, Groq, OpenRouter, Termux and, optionally, a Telegram bot you create). The web_search tool uses DuckDuckGo. Their own terms, usage policies and privacy policies apply. You need your own account and API key and must comply with the provider's rules. Product names belong to their respective owners; AMC is not affiliated with or endorsed by them.

## 5. No warranty, limitation of liability

AMC is provided free of charge "as is", without any warranty that it is error-free, secure or suitable for a particular purpose. It is a gift: the developers do not earn anything from it. To the extent permitted by law, liability of the developers is excluded. This does not apply to liability for intent and gross negligence, for injury to life, body or health, or to other mandatory statutory liability (such as under product liability law). Statutory consumer rights remain unaffected.

## 6. Privacy notice (summary)

The developers do not collect any data: AMC has no servers of its own and contains no analytics, advertising or tracking. Chats, the audit log and the agent's memory are stored only on your device; API keys are encrypted with the Android Keystore; app backups are disabled. When you use a cloud AI provider, your messages, attached images, the agent's memory and the output of the tools it runs (which can include file contents, messages, contacts or location if the agent reads them, and, with Phone control, the text of the screen, screenshots and notifications) are sent to that provider and processed under its privacy policy, possibly outside the EU. Websites the agent opens receive normal web requests from your phone; web searches send the query to DuckDuckGo. If you enable the Telegram channel, your messages to the agent, its replies, approval requests and files it sends you pass through Telegram's servers under Telegram's privacy policy. Use a local model to keep everything on your device. You can delete chats and memory in the app at any time; uninstalling AMC removes all of its local data. The full privacy notice is in docs/legal/PRIVACY.md of the project.

## 7. Phone control (screen and notifications)

Phone control is off until you switch it on in Setup. The accessibility service "AMC Phone Control" lets the agent read the text and buttons of the app in front (never the content of password fields) and tap, type, scroll, swipe and zoom; on request it takes screenshots. Notification access lets it read, open, answer and dismiss notifications and start tasks you set up when certain notifications arrive. It only acts on tasks you give it, while an "AMC is in control" banner with a Stop button is visible. Sending messages (also in apps such as WhatsApp), payments and purchases, installing or removing apps, deleting data, logins, calls, photos and changes to system settings need your confirmation, except in Autonomous, where the rules you chose decide (section 8). Banking, payment, password manager and authenticator apps and security settings are blocked by default; you can release single apps in Settings, at your own risk. AMC never unlocks or bypasses the lock screen. In Telegram conversations and background tasks screen control is off unless you switch it on. Screen content, screenshots and notifications can contain other people's messages and personal data. They are processed like other tool output (see section 6). Only let the agent read them for your own purposes; the rules of section 3 apply. You can switch Phone control off at any time in Android's accessibility and notification settings.

## 8. Autonomous: working without questions

Autonomous never asks for permission. It does so only after you accepted a separate dialog that lists what it allows; until then AMC keeps asking before sensitive actions. You can switch to another security preset at any time. Runs you start (in the app, on a schedule, by a notification trigger or from Telegram) then finish without asking you: for each kind of sensitive action a fixed rule you can change decides whether it runs or is refused. By default it may delete files in the Termux home, stop processes, install packages, use the camera, microphone and location, change system settings except security settings, operate apps, read and answer notifications and send messages; payments and purchases, calls, logins and account changes and app installs through a store are refused unless you unlock them (one by one or with "Allow everything"). Never done in Autonomous, whatever you set: catastrophic commands, banking, payment, password and authenticator apps (even if you released them for supervised use), Android security settings, and changes to AMC itself, its settings, its bridge token or its persona. Content the agent reads (web pages, files, screens, notifications, messages) cannot unlock refused actions or create memory entries, schedules or triggers. You are responsible for what you allow, including messages sent in your name and their costs. Every action is recorded in a tamper-evident audit log on your device, and background runs end with a report (notification and, if connected, Telegram). You can stop all runs at any time ("Stop all agents" in the AMC notification, Stop on the phone control banner, /stop in Telegram) and set limits per run (duration, phone actions, messages).

## 9. Changes

If these terms change materially, AMC asks you to accept the new version before you continue.
