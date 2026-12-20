# Nostos

**A native Android home for the models you run.** Connect an OpenAI-compatible server, choose a model or agent, then type, talk or use Android’s assistant gesture. Inference runs at the endpoints you choose. Chats, attachments and drafts live on your device.

Built in Kotlin with Jetpack Compose and Material 3. No Nostos account, analytics, Play Services dependency or built-in inference provider. Android 12 or newer.

| Welcome | Chat | Voice |
| :---: | :---: | :---: |
| ![Warm stone onboarding with a sailboat returning to the harbour](docs/screenshots/welcome.png) | ![Light chat showing a walking plan and a completed calculation](docs/screenshots/chat.png) | ![A live voice turn with both transcripts, audio timing and call controls](docs/screenshots/voice.png) |

## Install and connect

1. Download [Nostos-v0.1.4.apk](https://github.com/gadgethd/nostos/releases/download/v0.1.4/Nostos-v0.1.4.apk) and its [SHA-256 file](https://github.com/gadgethd/nostos/releases/download/v0.1.4/Nostos-v0.1.4.apk.sha256) from the [v0.1.4 release](https://github.com/gadgethd/nostos/releases/tag/v0.1.4). Compare the digest with [the tested build](releases/v0.1.4.sha256). On a computer you can run `sha256sum -c Nostos-v0.1.4.apk.sha256` in the download directory.
2. Open the APK on Android and allow that installer when prompted. You can also use `adb install -r Nostos-v0.1.4.apk` on a connected test device.
3. Tap **Connect an endpoint** and enter an IP address, a host with an optional port, or a full base URL such as `https://ai.example/lab/v1`. Bare addresses use HTTPS and add `/v1` if you leave out the path. Full URLs keep your prefix. Enter a key if needed.
4. Select **Chat Completions** or **Responses**. **Save** looks up the catalogs and lets you pick a model. **Discover services & models** shows a summary first. To configure voice with the same address, choose **Save & set up voice**. For offline setup, turn off **Discover on save** and type a model ID.
5. Check the model and destination above the chat. Selecting a different destination starts a separate conversation. The menu opens local search, pins and archives. **Explore offline** lets you use the app before adding a server.

For an unencrypted private network, enter a literal private address, read the warning and enable **Trust this LAN endpoint** for that profile. HTTP and WS expose keys, prompts and audio in transit. Prefer HTTPS. On Android 17, grant local network access in the editor or Nostos settings for LAN servers. On systems with a separate app network switch, enable that permission too. [Network policy and privacy](docs/privacy.md)

## New in v0.1.4

For a gateway with streaming speech, open **Settings → Voice → Turn-based → Speak the reply**. Choose the streaming model, enable **Stream speech over WebSocket**, tap **Preview speech** and save. This uses the same server at `/api/tts/stream` without sending the API key. The app sends the completed chat reply and plays audio as frames arrive. Transcription and chat still use their existing routes.

## New in v0.1.3

[Hands-free voice](#hands-free-voice) now starts automatically when you open Voice or use the Android assistant shortcut. It resumes after each reply. You can also enable interruption by speaking. Voice errors identify which request failed.

## New in v0.1.2

Nostos can find voice services on a managed gateway and run web and utility tools on your phone. Install the update over your existing copy to keep your chats and settings.

### Gateway catalogs

For a new private server address with no path, review the displayed `/v1` destination and **Gateway catalogs** switch. For a saved `/v1` endpoint, turn on **Gateway catalogs** in **Settings → Endpoints**, choose **Discover services & models** and save. Nostos can find speech models and matching voices that the text API leaves out. The extra requests go to the same server without your API key.

### On-device MCP

Two built-in servers run inside the app. The new tools are off by default. Choose individual tools under **Chat controls → Web & device tools** or set defaults for new chats and the Android assistant in **Settings → Tools & permissions**.

- **Nostos Utilities** provides the calculator and the phone’s local date and time.
- **Nostos Web** reads a public HTTPS page or an English Wikipedia article by title. Approve each page separately. The site sees the request and the model receives the extracted text. **Search this chat’s pages** searches the last 24 saved excerpts locally. [How on-device tools work](docs/tools.md#on-device-mcp)

| Services at one address | Speech model picker | On-device tools |
| :---: | :---: | :---: |
| ![Reported and previously used API routes for one demonstration server](docs/screenshots/discovery.png) | ![A saved speech model above other reported choices on the same server](docs/screenshots/speech-models.png) | ![Tool settings with page reading, Wikipedia, saved page search and local time disabled by default](docs/screenshots/tools.png) |

## One server for chat and voice

Tap the model at the top of a chat and choose **Refresh models**. Open **Settings → Voice** to review the transcription and speech servers. **Use chat server** brings both onto the current server if you previously used separate endpoints.

Tap the list beside a model field for role-specific matches or **All models**. Only one unambiguous reported or previously used model is suggested automatically. Check the IDs and save to apply them. The voice picker lists voice names separately from speech models. Servers can omit working models from their public list. In that case, type the ID and use **Preview speech**. A successful preview adds it to that server’s local list.

Nostos checks the [documented catalog paths](docs/privacy.md#service-discovery) for the selected layout. **Reported** describes metadata. **Alternate profile** and **Name only** are suggestions. **Used here** means a request succeeded on this device. Refreshing leaves your saved choices unchanged.

## Chat and tools

- Tap the model name to switch or refresh a cached catalog. Model details separate server claims from features observed during successful requests.
- Use the sliders for instructions, generation limits, temperature, reasoning options, structured output and per-chat tools. Some servers reject unsupported fields. Start with defaults and turn off tools if your text endpoint rejects them.
- Tap a message or its actions to copy, edit or branch. Regenerating asks before resending into a new branch. Stop cancels the stream. A partial answer and its status remain in history.
- **+** opens the system document picker. Supported inputs include images, UTF-8 text, Markdown, CSV and JSON. Compatible Responses servers can also receive PDFs. Files travel with subsequent turns in the same conversation.
- The calculator asks before running by default. Expand a tool card to inspect it. Approve external MCP servers in **Settings → Tools & permissions**, enable individual tools in the chat and review each invocation. A remote agent can operate its own tools independently.

## Hands-free voice

Opening **Voice** or invoking Nostos as Android’s default assistant starts listening once voice is configured and you grant microphone access. This includes upgrades from v0.1.2. Regular text chat and **Try the overlay** stay silent. To return to manual control, select **Push to talk** on the idle voice screen.

Pause after speaking to send a turn. The microphone pauses while Nostos prepares and plays the answer, then reopens automatically. **Review before sending** still waits for confirmation when enabled. Tap to interrupt, or enable **Interrupt by speaking** in voice settings to keep listening during replies. Speaker feedback can trigger this option. Mute pauses capture and leaving the foreground ends the call.

## Talk to your AI

Open **Settings → Voice** or tap the waveform in an empty composer.

| Mode | What to configure |
| --- | --- |
| Turn-based | One server can handle all three steps. Select **Transcriptions** or **Chat audio** for compatible audio-input models. Pick or type a **Speech model** and use **Preview speech**. Choose WAV, raw PCM or compatible WebSocket speech. |
| Realtime | Choose a compatible WebSocket service and model. Enter a voice and input transcription model if needed. Each session starts fresh. Audio starts after compatible session settings are confirmed. |

To split providers, add a **Voice service only** endpoint. Neither mode contacts a fallback speech provider. Chat audio enables transcript review by default. Grant microphone access when starting a call. In hands-free mode, adjust the noise threshold in voice settings. The hand button interrupts playback. The route picker lists call devices Android makes available. Leaving the foreground ends the call.

If your server swaps models out of memory, enable **Pre-warm chat model** under **Turn-based → Send to the current chat** and save. Nostos sends “Hi” once at call start with a one-token output limit while you can begin speaking. The switch applies only to that model and endpoint, including calls from the assistant. It starts off. This extra request can incur charges. It sends no conversation history and cannot guarantee a cache hit.

## Android assistant

Go to **Settings → Default assistant → Set as default assistant**, then choose Nostos in Android’s digital assistant settings. **Try the overlay** works before changing the default. Use the configured assistant gesture or button while unlocked.

| Compact | A model calls `show_panel` | Dark chat |
| :---: | :---: | :---: |
| ![Translucent assistant over the launcher with a blue orb](docs/screenshots/assistant.png) | ![Speaking assistant with a route table, local radio choices and a detail view](docs/screenshots/talking.png) | ![Dark chat with a copyable code block](docs/screenshots/dark.png) |

The overlay opens a fresh conversation. The assistant shortcut starts a configured hands-free call automatically. Tap the orb to interrupt playback. In push-to-talk mode, tap the orb to start and hold it to speak. **+** offers typing, attachments, call controls, details and **Open Nostos** as applicable. Closing cancels a pending request and restores your earlier conversation. Nostos ignores screen context.

A compatible agent can use the built-in [`show_panel` tool](docs/tools.md) for formatted instructions, comparisons and local interactive choices while speaking. Try asking it to compare two routes in a table with selectable alternatives. Tapping a choice changes the local explanation without sending a message.

![Wide layout with searchable local history and an active conversation](docs/screenshots/tablet.png)

All screenshots use synthetic data. The addresses are hidden with the in-app privacy setting. The voice timing shown here includes a fixture and a manual approval.

## Compatibility and verification

[Capability matrix](docs/capabilities.md) · [Checks and fixture guide](docs/testing.md) · [Release notes](releases/v0.1.4.md)

The test gateway supported streaming chat, native function results, on-screen panels, vision and turn-based voice on selected routes. Responses varied by model. A separate WebSocket fixture verified Realtime, interruption and tool results. Check the matrix before choosing a mode.

## Build

Use JDK 21 and the Android SDK with platform 37.0 and build tools 36.0.0. Set `ANDROID_HOME` and `JAVA_HOME` for your installation. The wrapper pins Gradle and its distribution checksum.

```sh
./gradlew :app:lintDebug :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew :app:connectedDebugAndroidTest
./gradlew :app:assembleRelease
```

The connected suite needs an unlocked English phone emulator. Debug APKs use `dev.nostos.debug`. The release build uses `dev.nostos` and is unsigned without the external distribution credentials. Outputs are under `app/build/outputs/apk/`. See [building and publishing](docs/release.md) for signing, verification and the tag workflow.

## License

Nostos is licensed under the [GNU Affero General Public License, version 3 only](LICENSE) (SPDX `AGPL-3.0-only`).
