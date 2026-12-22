# Nostos

**A native Android home for the models you run.** Connect an OpenAI-compatible server, choose a model or agent, then type, talk or use Android’s assistant gesture. Inference runs at the endpoints you choose. Chats, attachments and drafts live on your device.

Built in Kotlin with Jetpack Compose and Material 3. No Nostos account, analytics, Play Services dependency or built-in inference provider. Android 12 or newer.

**[Nostos v0.2.1](releases/v0.2.1.md)** · Live search, weather and assistant tools for Android. Screenshots use synthetic conversations.

| Home | A conversation | Hands-free voice |
| :---: | :---: | :---: |
| ![Home with a copper Beacon and the message composer](docs/screenshots/home.png) | ![A synthetic stargazing question, formatted answer and message actions](docs/screenshots/chat.png) | ![Beacon during playback with controls for captions, typing, muting and ending the call](docs/screenshots/voice.png) |

See [the tablet layout](docs/screenshots/tablet.png) and [Settings in dark mode](docs/screenshots/dark.png). Choose **Settings → Appearance** to follow the system, select a theme or use Android’s dynamic colours.

## Get the app

**Already on v0.2.0?** Install this update over the existing app. Keep your chats, keys and settings. Choose **Try assistant tools** in chat to add the new tools to this profile and the open conversation.

**Coming from v0.1.x? Export any chats you want to keep and save your server settings before uninstalling.** Android requires a fresh install because the signing key changed. Uninstalling deletes local chats, recordings, drafts, settings and stored credentials. Markdown exports are readable copies and cannot restore the app. After uninstalling the old version, install v0.2.1 and reconnect your server.

1. Download [Nostos-v0.2.1.apk](https://github.com/gadgethd/nostos/releases/download/v0.2.1/Nostos-v0.2.1.apk) and its [SHA-256 file](https://github.com/gadgethd/nostos/releases/download/v0.2.1/Nostos-v0.2.1.apk.sha256) from the [v0.2.1 release](https://github.com/gadgethd/nostos/releases/tag/v0.2.1). Compare the digest with [the tested build](releases/v0.2.1.sha256). On a computer you can run `sha256sum -c Nostos-v0.2.1.apk.sha256` in the download directory.
2. Open the APK on Android and allow that installer when prompted. You can also use `adb install -r Nostos-v0.2.1.apk` on a connected test device.

## Connect a server

1. Enter a server address once. For example, `https://ai.example/lab/v1` keeps the reverse proxy prefix. A bare host defaults to HTTPS and `/v1`. Enter a key if needed.
2. Tap **Find models**. Review the chat, transcription, speech and Realtime choices. A model list may contain names alone. If a role is missing, open it and enter an ID or leave the service off. You can also **Enter models manually**.
3. **Test services** is optional. It sends short synthetic requests and reports each result separately. Continue with the services you have. You can skip the Android assistant offer.
4. Open **Conversations → Settings** to switch servers, adjust voice, change appearance or review tool permissions. New chats and the assistant use the default profile. Existing chats keep their original server. Moving context to another destination requires a separate decision.

**Use offline** lets you open local history without a server. To use unencrypted HTTP or WS, enter a supported literal private address and explicitly enable **Trust unencrypted LAN**. This exposes keys, prompts and audio on that network. Prefer HTTPS and WSS. Android 17 also requires local network access for LAN servers. Check the app network permission on systems that provide one.

| One address | Model review | Speech choices |
| :---: | :---: | :---: |
| ![First-run server setup](docs/screenshots/welcome.png) | ![Review of the roles reported by a synthetic server](docs/screenshots/discovery.png) | ![Choosing the speech service and a voice](docs/screenshots/speech-models.png) |

## Write, talk and pick up where you left off

- **Type** in the composer to see the model. A model with thinking levels gives you a quick adjustment. Open the full list to search across servers. The **+** menu opens the camera, photos, file picker and tools.
- **Dictate** with the composer microphone to fill an editable draft. Nostos requests Android’s on-device recognizer by default. If unavailable, you can type or explicitly select your transcription server in **Voice & dictation**.
- **Continue** in the same conversation when moving between voice and text. Tap your message to edit in a branch. Copy a code block, regenerate a reply, inspect token counts or export Markdown. Text, attachments and local drafts stay available offline.
- **Find earlier chats** in Conversations. Search, pin, rename or archive locally. Swipe up on Home or an idle composer to start fresh. Open the arrow beside **New chat** for a temporary conversation. It stays in memory across voice and text until ended.
- **Use a panel** to compare options. Only your last choice goes with your next spoken or typed message. Uncheck **Include this choice with my next message** to keep it local, or check it again to reuse it. Tapping an option alone sends nothing. You can still inspect a dismissed panel in the original reply.

## Voice and the Android assistant

Home keeps the microphone off. Tap Beacon or the waveform to enter voice. Choose **Hands-free** to start listening on entry and rearm after a reply. With hands-free off, start the call, hold Beacon to talk and release to send. Slide off to cancel. Tap Beacon during speech to interrupt. The optional **Interrupt by speaking** setting keeps the mic active during playback.

| Mode | What happens |
| --- | --- |
| Turn-based | The transcription service receives the utterance. The selected chat model receives text, then the speech service reads the final answer. Review transcripts or enable one small, separate chat pre-warm request per call. |
| Realtime | One explicitly selected WebSocket service handles audio both ways. It needs compatible session settings and audio events. A failed connection stops the call and shows the failed step. |
| Streaming speech | WAV playback starts as data arrives. An optional legacy speech socket is available on compatible gateways for turn-based output. |

**Brief spoken replies** asks for short answers to simple questions. You can still ask for detail. This is on by default in **Voice & dictation**, unless the chat has custom instructions or a JSON format. It leaves typed messages alone.

If the speech server rejects a long answer, **Hear reply in parts** can read that answer without restarting the call or repeating any actions. Review the destination and request count before you confirm. To use shorter requests for future answers, turn on **Voice & dictation → Speech output → Split long replies**. This setting is off by default. It can make up to eight requests per reply and may cost more.

If a server leaves out its context limit confirmation, the call stops before listening. Choose **Review context limit** to read what that means. **Allow & retry** remembers your decision for this profile, model and route. A server that explicitly enables automatic trimming still cannot connect.

Realtime normally asks the server to remove the part of a reply you didn’t hear. If your server supports cancellation alone, you can enable **Cancel without trimming** for that model and route. The server may then use unheard words in later replies. See [Realtime privacy and compatibility](docs/privacy.md).

Use **Pause & sensitivity → Test listening** to practise a sentence with pauses. This check stays on the phone. Balanced waits 960 ms after speech. Choose Quick for shorter turns or Relaxed if the app cuts you off. Updates preserve existing timing and sensitivity. Older values may appear under Custom.

The microphone controls in a call show the audio route, captions and transcript. When original assistant audio is saved you can replay it offline. Set a size limit in **Privacy & data** to remove the oldest recordings first. Regenerating missing audio asks before contacting the speech service. Nostos does not archive microphone recordings.

Select Nostos as the Android assistant in setup or **Settings → Default assistant**. The system gesture or button opens a fresh conversation while unlocked. The overlay ignores the underlying screen and its contents. Dismiss to stop the call and return to the previous app, or open Nostos to continue. Gesture and audio routing support vary by device.

| Assistant | Interactive panel | Tools |
| :---: | :---: | :---: |
| ![Android assistant listening over the home screen](docs/screenshots/assistant.png) | ![An interactive route choice in a call](docs/screenshots/talking.png) | ![Tool permissions with YOLO off](docs/screenshots/tools.png) |

## Tools and privacy

Choose **Settings → Tools & MCP** for the profile, then restrict individual chats. Displaying panels needs no approval. With **YOLO off**, Nostos asks before each non-display action. Use touch or a spoken decision in a configured call. Turning YOLO on approves every enabled action automatically, including external actions that can change data. Tools run independently by an inference server remain under its control.

| A question from clues | An opened source | Notes and tasks |
| :---: | :---: | :---: |
| ![Identifying London’s postal train and checking its ride length](docs/screenshots/research.png) | ![The cited passage with links and an option to search this site](docs/screenshots/passage.png) | ![A notebook with shopping and weekend tasks](docs/screenshots/book.png) |

Try “Will it rain in Bath tomorrow?” or “Search the web for the museum’s opening hours.” New profiles offer live search, weather, places, everyday conversions, phone actions and a local notebook. You can also choose **+ → Web search** for a direct search or forecast, even without a working model. These direct results stay in the sheet.

- **Web research** can start from a vague clue, filter by site or date, search news and read public pages. Tap a citation or open **Sources** to see where the answer came from. You can read another page, follow a link or search the same site. For a known address use **+ → Web search → Page** to skip the search index. Check the original evidence before relying on an answer.
- **Search and weather** run from the phone. New profiles search with Parallel. Choose Firecrawl under **Search provider**, or select either for one manual lookup. The provider sees your search and IP address. Both have usage limits. Each supports a separate optional key. Weather and place names use Open-Meteo and GeoNames.
- **Calendar** is optional. Checking availability reads times from visible calendars. The approval asks separately for titles when they’re needed.
- **Approximate location** starts off. Enable it in Tools & MCP and grant Android permission for local questions. You can always name a town instead. Local weather sends rounded coordinates to Open-Meteo and returns a forecast without coordinates to the model.
- **Notebook** keeps notes and tasks for this profile. Open **+ → Notebook** to manage them. Choose **Add a reminder** for a local notification. Assistant reminders and calendar reading are separate opt-ins. Android can delay alerts. The model cannot use notebook tools in temporary chats.
- **Phone actions** open apps, settings, timers, alarms, maps, a dialler or drafts for texts, email and calendar events. You finish a draft or place a call in the other app.
- **MCP** supports several reviewed servers per profile. Choose **Add MCP server** to see [example servers](docs/screenshots/examples.png) or enter your own address. Model-driven requests require a model and route with native tool support.

[Privacy and networking](docs/privacy.md) · [Tool contracts](docs/tools.md) · [Compatibility](docs/capabilities.md) · [Regression tests](docs/testing.md) · [v0.2.1 release notes](releases/v0.2.1.md)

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
