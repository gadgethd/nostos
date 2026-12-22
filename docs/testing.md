# Verifying Nostos

All checked-in fixtures run locally with synthetic inputs. Keep credentials, real conversations, personal files, recorded audio and real server addresses out of tests. Use a dedicated, unlocked English phone emulator. The test runner isolates its profiles, conversations and recordings. Some tests grant microphone permission or exercise the clipboard on debug emulators. Never run them on a personal device.

## Emulator setup

For the Android 17 system image, verify that the AVD’s `target` matches the SDK image version before starting it. In our tests an older command-line tool wrote `target=android-0` for an Android 37.0 image. Android booted, but the emulator’s graphics driver crashed during system task snapshots. Setting `target=android-37.0` in the stopped test AVD’s `.ini` file resolved it. This setting belongs to the emulator and has no effect on the app’s target SDK.

## Automated checks

Follow the [build guide](release.md) to set up Android and JDK 21. Before running connected tests, use `adb devices` to verify that the disposable emulator is the only device connected. Allow Android to finish first boot. If you also plan to test a clean installation, run that check first or use a second fresh emulator.

```sh
python3 -m unittest discover -s tools -p 'test_*.py'
./gradlew :app:lintDebug :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew :app:connectedDebugAndroidTest
```

| Suite | Coverage |
| --- | --- |
| [Release](../tools/test_publish.py) | Simulated draft verification, public and private repositories, changed tags, switched visibility and replaced uploads |
| [Secure transport](../app/src/test/java/dev/nostos/SecureTransportTest.kt) | A local test certificate, HTTPS and secure Realtime, untrusted certificate rejection, path and credential scope, redirect refusal |
| [Wire](../app/src/test/java/dev/nostos/WireTest.kt) | Prefixed addresses, destination changes, fragmented UTF-8 and multi-line SSE, overlapping tool calls, structured options, reasoning, usage and malformed responses |
| [Discovery](../app/src/test/java/dev/nostos/DiscoveryTest.kt) | One scoped model list, address shorthand, recognizer-only and speaker-only services, hidden models, credential isolation, malformed and repeated catalogs, cancellation and old profiles |
| [Gateway](../app/src/test/java/dev/nostos/GatewayTest.kt) | Gateway opt-in, exact origin and path, anonymous catalogs, missing documentation, voice bindings, streaming candidates and rejected metadata |
| [Service routes](../app/src/test/java/dev/nostos/RoutesTest.kt) | Independent credentials, route-specific exceptions for context and interruption, reasoning settings and precise error messages |
| [Server editor](../app/src/test/java/dev/nostos/ServerFormTest.kt) | Changes to addresses, paths and overrides, temporary keys, stale test results and duplicated status labels |
| [Engine](../app/src/test/java/dev/nostos/EngineTest.kt) | Native continuations, call IDs, cancellation, redirect refusal, denied calls, interrupted audio context and replay prevention |
| [Sending safely](../app/src/test/java/dev/nostos/DispatchTest.kt) | Idle connections, failed uploads, avoiding a repeated recording and keeping unsent content out of later turns |
| [Conversation state](../app/src/test/java/dev/nostos/ContinuityTest.kt) | Delivering the latest panel choice once, blocking active markup and checking permissions before and after approval |
| [Tools](../app/src/test/java/dev/nostos/ToolTest.kt) | Strict arguments, local panels, MCP negotiation, schema changes, cancellation after dispatch and duplicate suppression |
| [Assistant functions](../app/src/test/java/dev/nostos/AssistantToolsTest.kt) | Profile grants and denial, coarse location, weather reports, time zones, calendar privacy, task alerts, drafts and prompt configuration. |
| [Web research](../app/src/test/java/dev/nostos/WebResearchTest.kt) | Both provider formats, date and site boundaries, tracking removal, same-host redirects, navigation links, rate limits, no speculative answer after a provider outage, source attribution, local full-page matching and final answer limits. |
| [External MCP](../app/src/test/java/dev/nostos/ConnectedToolsTest.kt) | Pagination, duplicate names, nested schemas, changed definitions, server rejection and bounded structured results. |
| [On-device MCP](../app/src/test/java/dev/nostos/DeviceMcpTest.kt) | In-memory sessions, opt-ins, clock, public DNS validation, denied and duplicate requests, inert extraction, boundary words, per-chat search, size limits and cancellation |
| [Voice](../app/src/test/java/dev/nostos/VoiceTest.kt) | Session negotiation, reconnection, playback truncation, noise, focus, transcript review, model-specific pre-warming, stalled and rejected wake-up requests, mute, barge-in, split services, an approved calculation and a fixture page read with reply-only speech |
| [Streaming speech](../app/src/test/java/dev/nostos/StreamingSpeechTest.kt) | One connection for multiple phrases, playback before completion, opt-in by destination and no fallback on a broken stream |
| [Spoken replies](../app/src/test/java/dev/nostos/SpokenRepliesTest.kt) | Request-only voice guidance on both text protocols, custom instructions, structured output, profile opt-out and typed follow-ups |
| [Speaker echo](../app/src/test/java/dev/nostos/SpeakerReferenceTest.kt) | Delayed and attenuated output, six rates in mono and stereo, mixed speech, playback head position and stale buffers |
| [Beacon during playback](../app/src/test/java/dev/nostos/PlaybackEnergyTest.kt) | Signal level across network packet sizes, pauses between segments and resumption at the playback head |
| [Audio size calculation](../app/src/test/java/dev/nostos/AudioBudgetTest.kt) | Boundary values, tied timestamps and archives larger than 2 GiB |
| [Beacon rendering](../app/src/androidTest/java/dev/nostos/BeaconTest.kt) | Android pixel checks for the amber core and strands at two sizes, stable output at different audio levels with motion off, and visible changes between listening and thinking |
| [Adaptive layouts](../app/src/androidTest/java/dev/nostos/CompactLayoutTest.kt) | Resizing without rotating, the Beacon touch target during panel expansion, landscape choices at 160% text, scrolling to the last option, readable token counts and keeping the conversation clear of both the keyboard and the clock |
| [Sending after resize](../app/src/androidTest/java/dev/nostos/SendLayoutTest.kt) | Reopen a saved draft and shrink the window. A touch at the previous Send position must leave the draft intact. One touch at its new position must send exactly one request. |
| [Document and reply](../app/src/androidTest/java/dev/nostos/AttachmentFlowTest.kt) | Check the draft and attachment, wait for the software keyboard when enabled, then tap Send once. Check receipt of the file content separately from reply completion, copying code, export and regeneration. |
| [Multiline editing](../app/src/androidTest/java/dev/nostos/CompactLayoutTest.kt) | Shrinking the editor to one row, moving either end of a selection, scrolling a seven-line draft and editing the first and last lines. Tapping the visible row catches a hidden caret even when the editor reports the right selection. |
| [Keyboard and cursor](../app/src/androidTest/java/dev/nostos/WorkspaceFlowTest.kt) | Send an update for the previous word through the Android input connection while the user moves a selection. Also replace text and move again in one frame. A separate test checks that a temporary chat accepts a cursor move and restores it even when the screen is recreated before the next frame. |
| [Shorter speech requests](../app/src/test/java/dev/nostos/SpeechPartsTest.kt) | Explicit permission, changes of server or voice, ordered audio, cancellation, format changes, server errors and request limits. [Voice controls](../app/src/androidTest/java/dev/nostos/CallUiTest.kt) also covers opting in from Settings, saving a single recording, one-time playback after a failure, stopping between parts and a refused section. |
| [Voice buffers](../app/src/test/java/dev/nostos/VoiceBufferTest.kt) | Oversized speech, truncated headers, stalled WebSocket cancellation, binary handshake rejection and bounded queues |
| [First run](../app/src/androidTest/java/dev/nostos/FirstRunTest.kt) | Names-only discovery, offline manual entry, chat without voice, skipping the assistant offer, testing and restoring a custom path and key |
| [Conversation walkthrough](../app/src/androidTest/java/dev/nostos/ConversationTest.kt) | From a trusted local connection through streaming, approvals, a branch, offline reopening and the Android assistant |
| [Leaving an approval](../app/src/androidTest/java/dev/nostos/WorkspaceFlowTest.kt) | Background the chat or pause the Android assistant with a calculator request open. The pending action should be interrupted, a late approval should fail and the server should receive no follow-up. [Denying an action](../app/src/androidTest/java/dev/nostos/DeviceToolsUiTest.kt) explicitly sends a denial and continues the conversation. |
| [Server setup](../app/src/androidTest/java/dev/nostos/ServiceSetupTest.kt) | Root paths with an explicit key, one address for every voice role, cached model and voice pickers, separate service refresh, new and existing gateway profiles and unchanged saved choices |
| [Server and chat navigation](../app/src/androidTest/java/dev/nostos/WorkspaceFlowTest.kt) | Switching whole profiles, drafts during failed requests, partial replies, text selection in saved and temporary chats across recreation, theme and status bar contrast, permission limits, model controls across branches, local history and cancelling a slow test |
| [Voice controls](../app/src/androidTest/java/dev/nostos/CallUiTest.kt) | Two hands-free turns, hold and cancel, transcription denial, distinguishing structured allocation errors from echoed speech, dictation, listening checks, spoken and touch decisions, late approval transcripts after leaving the call, temporary panel handoff |
| [Input privacy](../app/src/androidTest/java/dev/nostos/CallUiTest.kt) | Checks a synthetic signal in the transcription upload and looks for raw and Base64 samples in the test database, journal files, recording directory and Markdown export after completion, cancellation, failure and interruption |
| [Reading order](../app/src/androidTest/java/dev/nostos/ReadingOrderTest.kt) | Numbered lists and nested bullet items in the merged accessibility tree |
| [Temporary conversations](../app/src/androidTest/java/dev/nostos/WorkspaceFlowTest.kt) | Changing the default before typing, retaining custom chat instructions, ending a session with Back or the menu, and starting a saved chat explicitly |
| [Realtime](../app/src/androidTest/java/dev/nostos/RealtimeUiTest.kt) | Local WebSocket with 24 kHz audio, tool responses, missing transcripts, selection across collapsed and replaced panels, dismissing without sending, declining a context transfer and assistant 403 |
| [Voice without a text model](../app/src/androidTest/java/dev/nostos/VoiceOnlyTest.kt) | Starting hands-free once, saving pre-warm choices and connecting only on first hold in push-to-talk mode |
| [Playback](../app/src/androidTest/java/dev/nostos/PlaybackTest.kt) | Android playback head, short clips, interrupt and flush, original speech replay and explicit speech regeneration |
| [Audio limits](../app/src/androidTest/java/dev/nostos/AudioLimitTest.kt) | Cancel or confirm a lower limit, compare the preview to the actual oldest-first removal across chats, keep clips that fit exactly, and delete audio without losing attachments |
| [Audio recovery](../app/src/androidTest/java/dev/nostos/RecordingRecoveryTest.kt) | Durability after reopening, interrupted playback, orphan files, full storage and deleting one conversation without losing another |
| [Attachments](../app/src/androidTest/java/dev/nostos/AttachmentFlowTest.kt) | Camera and picker contracts with synthetic results, cancelled replacements, clipboard, editing a branch and exporting the selected conversation after switching chats |
| [Upgrade](../app/src/androidTest/java/dev/nostos/UpgradeTest.kt) | Database migration, offline continuity, old service selections and rollback |
| [Storage and credentials](../app/src/androidTest/java/dev/nostos/StorageTest.kt) | Migration and offline search, credential scope, protected exports, redirect refusal, picker access and image metadata removal |
| [Startup recovery](../app/src/androidTest/java/dev/nostos/HistoryStartupTest.kt) | A damaged test database stays in place with its original audio. After restoring the fixture, Try again opens the saved draft and reply offline. |
| [Assistant UI](../app/src/androidTest/java/dev/nostos/AssistantToolsUiTest.kt) | Upgrade opt-in, denial, manual weather and search, provider-specific key storage, direct address review, citations and search activity, notebook changes and a complete custom MCP connection and call. |
| [Calendar and notebook](../app/src/androidTest/java/dev/nostos/AssistantDataTest.kt) | Calendar projection and boundaries, cross-profile isolation, Android handoffs and preserving upgraded preferences. |
| [Local reminders](../app/src/androidTest/java/dev/nostos/ReminderTest.kt) | SQLite scheduling and rollback, reopened history, snoozing, stale actions, revoked permission and profile removal with a simulated notification service. |
| [Assistant entry](../app/src/androidTest/java/dev/nostos/ShortcutEntranceTest.kt) | Default-assistant control position and cold entry. [Launcher artwork](../app/src/androidTest/java/dev/nostos/LauncherArtworkTest.kt) checks the activity’s splash theme and compares adaptive icon padding with the live orb. |
| [Launch animation](../app/src/test/java/dev/nostos/LaunchTransitionTest.kt) | The first frame matches the [Android splash sizing](https://developer.android.com/develop/ui/views/launch/splash-screen), the artwork lands on the measured Beacon and the fade never reverses. |
| [Android device tools](../app/src/androidTest/java/dev/nostos/DeviceToolsUiTest.kt) | New-chat defaults, opt-in for an existing conversation, hidden addresses, URL approval before network access, denial, time and empty local search |
| [Android](../app/src/androidTest/java/dev/nostos) | Keystore isolation, migrations, pending message recovery, picker access, image sanitization, local-only navigation, HTTP policy, offline search, branching, separate voice service, persistence of pre-warm settings and assistant isolation |

## Continuous integration

The [lint configuration](../app/lint.xml) treats two layout regressions as errors. Use the current window size for compact controls and read animated offsets in the placement lambda so the entire screen can stay composed.

The [Android workflow](../.github/workflows/android.yml) checks the pinned wrapper, Python tests, JVM tests, lint and both app variants. Three independent jobs then test Android 12, 14 and 17 (API 31, 34 and 37). Each builds the debug APK from the same commit, verifies the newly created emulator’s target before boot and checks Android’s reported API level afterwards. The Android 17 job corrects the older tools’ target spelling for the 37.0 image. All three report results even if one fails.

The initial build runs `:app:prepareDeviceTestRuntime` to cache the host tools used by Android instrumentation. Each device job checks the runtime before booting a disposable emulator, so missing dependencies surface early. The Gradle instrumentation step then runs offline.

Each job starts a local loopback fixture. It exercises the installed APK through Android’s accessibility tree and invokes the system assistant from Home for a call and a switch to typing. It restores the original assistant role and revokes the microphone grant before running instrumentation with the keyboard enabled. A missing report or skipped Android test fails the job. All jobs must pass before a tagged build can be published. Tests use no private inference gateway, external speech provider or release credentials.

On the disposable Android 14 emulator, [the shortcut check](../tools/ci_assistant.py) also blocks system microphone access during an active recording after the server connection is removed. It verifies that the app stops the call, restores the original system setting and checks recording again. Only a tap on **Retry** should resume capture. The Android tests simulate this interruption during dictation and spoken approval. A local Realtime peer sees the first microphone frames and checks that the socket closes without committing the interrupted turn. A JVM test releases a held button after capture was blocked and checks that no request was sent.

## Clean installation

Put `adb`, `aapt` and `apksigner` on PATH. Use a fresh English phone emulator with a hardware keyboard and the on-screen keyboard hidden while the hardware keyboard is active. The check refuses a physical phone, any existing Nostos installation, an unrelated fixture or an occupied reverse mapping on device port 8765. Set `ANDROID_SERIAL` to the dedicated emulator listed by `adb devices`.

In one terminal, start the [loopback fixture](../tools/fixture.py). For the optional voice checks also install `espeak-ng` and `ffmpeg` on the development machine.

```sh
python3 -m venv .venv
. .venv/bin/activate
python3 -m pip install -r tools/requirements.txt
python3 -u tools/fixture.py
```

In another terminal, run the [black-box check](../tools/device_smoke.py) against the debug build. If the default host port is occupied, pass the same free port to both Python commands with `--port`. The device side stays on 8765.

```sh
python3 tools/device_smoke.py --debug app/build/outputs/apk/debug/app-debug.apk
```

For a release candidate, place the exact signed APK and checksum in `dist/`. Set `VERSION` to the intended tag including the leading `v`. On another clean emulator, run the release verifier and omit `--debug`.

```sh
python3 tools/verify_apk.py "$VERSION"
python3 tools/device_smoke.py "dist/Nostos-$VERSION.apk"
```

This installs the APK, confirms that both manual entry and discovery refuse an untrusted HTTP address without contacting the server, approves that exact destination and chooses chat, transcription and speech settings from a single server. It checks a streamed reply and usage, approves the calculator, opens an assistant panel and verifies draft isolation. It removes its port mapping, force-stops the app, relaunches offline, reopens the saved conversation and verifies cached Realtime and speech choices. It refuses to overwrite an installation or operate on a physical device. The test app and its synthetic history remain available for inspection.

## Interactive checks

With the fixture still running, use `adb reverse --no-rebind tcp:8765 tcp:8765` (replace the second port if needed). Use the profile the smoke test created or configure HTTP on the numeric IPv4 loopback address, port 8765, path `/demo/v1`, no key, model `Orion`. Approve cleartext for that test address. Keep streaming on for tool calls. Repeat with a separate Responses profile.

- Send `code`, `compare`, `calculate` and `slow` as separate turns. Copy code, change a panel selection, deny a calculation, then stop the long stream. Selection must leave the fixture event count unchanged.
- Send `malformed`, `empty`, `auth` and `context-limit` individually. Inspect the error and retained history. Interrupt a stream by stopping the fixture. Restart it and send a fresh turn. There should be no automatic replay.
- Test the system assistant picker, launch gesture, **+** menu and dismiss button. Try typing with a large font and the keyboard visible. An existing draft should survive a separate assistant invocation.
- Check a wide layout, dark theme, a larger font scale and the order of accessible labels. Verify the destination is still visible before sending.
- Select one word of a two-line draft and rotate the phone. Type a replacement, then rotate back. Only the selected word should change. Repeat with the keyboard dismissed and check that it stays closed. Try a temporary chat and check that ending it leaves no search result for the draft.
- Rotate a call with an interactive panel to landscape at 160% text. Mute, scroll to the last option, select it and switch to typing. Check the input, selection and send controls with the keyboard open, then dismiss it to read the conversation again.

### Service discovery and upgrades

1. In the editor, enter a host and optional port with no scheme. Check the expanded HTTPS URL. A bare address adds `/v1`, while the example fixture needs its explicit `/demo/v1` prefix. No requests should appear while typing.
2. Choose **Find models**. Check the fixture reports one request to the model list. Review `Orion` for chat, `Listen` for transcription, `Sonata` and `Cove` for speech and `Call` for Realtime. Choose `Wren` in Realtime. **Continue** should work without any inference. On a separate run, try **Test services**, cancel a running check and verify only finished results are retained.
3. Preview speech with the fixture available. Check that the synthesis model becomes **Used here** and remains available after a refresh. Stop the fixture. Open each picker offline and check that a failed refresh leaves previous choices intact.
4. For the v0.2.0 signing change, check that Android rejects an in-place update over v0.1.4 on a disposable emulator. Use a fresh emulator to test v0.2.0 installation. For later upgrades, start with v0.2.0 on a separate test emulator. Save a conversation, a draft, service overrides, voice IDs and the pre-warm toggle. Install a newer variant with the same package and signing certificate using `adb install -r`. Check the original settings offline before refreshing and verify the selection after a fresh lookup. A debug-to-debug upgrade checks migration but cannot verify the production signature.

### Personal assistant walkthrough

Use synthetic inputs on a disposable AVD. CI runs local peers. Live checks use a separately configured endpoint and public services and must keep keys, hostnames and real user data outside the repository.

1. Ask about weather without naming a place and keep location off. Expect a clarification. Give a town and check local time, units, next few hours and source. Deny and then grant approximate location on the AVD. With simulated coordinates, check that a local forecast exposes no coordinates in the result.
2. Search for a place from vague clues, ask for a specific page on its official site, then check two details buried in different sections. Open **Sources** and verify each claim. Check a site filter, recent news and empty results. Deny one page. Verify the app sends no hidden requests to another service after an error. In **+ → Web search → Page**, preview an address and close the sheet. Confirm there is no request. Read the same page with a specific focus and check the site is the only destination.
3. Review a public read-only server, enable one tool for this conversation and approve a request. Check the response content. Verify that no unsupported tool appears. Disable it, replace the definition at a local peer and confirm the action cannot run.
4. Save and recall a note. Create a shopping task, find it and mark it done. Deny notifications, grant access, schedule a timed task and leave the app. Open its notification, snooze and complete it. Confirm the prior alarm cannot fire again. Check startup after a reboot.
5. Ask for availability, then an agenda with titles. Confirm the approval changes and raw event data is absent from stored receipts. Verify manual drafts never send a message or save an event. Try a nonexistent app name and check the error.
6. Invoke the Android assistant from Home in both voice modes. Check spoken approval and denial, push-to-talk and hands-free, the context warning on a server with no confirmation, playback, interruption and microphone release. Try the system animation scale at zero. Inspect the drawer icon, cold splash and warm return to a saved conversation.

### On-device tools

1. In **Tools & MCP** allow an action for one server. In **Chat controls** restrict that action in an existing chat and verify it stays blocked even with YOLO enabled. Try the same action twice with YOLO off in a chat that allows it. Each proposal must require a fresh decision. Displaying a panel needs no permission.
2. With a tool-capable test model, request a public page. Deny the first attempt and verify no page access. In another turn check the exact proposed URL and approve it once. Check the source and text in the expanded result. Websites receive the path and query. Use only public, non-sensitive test inputs.
3. Restart the app and ask the model to search a distinctive word in that chat’s excerpts. Verify that the result retains the source and no website is contacted. Repeat in an unrelated empty conversation to check isolation.
4. During turn-based voice, request a page and then search that page from the next turn. Verify both tool results and check that speech receives the final answers. Test the assistant separately with the local clock enabled for new chats. The automated fixtures in this repository need no public network access.

### Turn-based voice

Use a fresh fixture process. Under **Voice & dictation → Turn-based**, select the test profile for transcription and speech. Use `Listen` for transcription and `Sonata` with voice `Cove` for streaming WAV. Leave **Review before sending** off for this check. First deny the microphone permission, then grant it in Android settings. Keep the host microphone disabled. Hold Beacon through a second of silence, then release and check that no turn is submitted. Feed synthetic speech to the emulator for actual turns, or use the controlled PCM input in the instrumentation tests.

For the pre-warm check, turn on **Pre-warm chat model** in the turn-based settings and save. In push-to-talk mode, opening Voice should produce no requests. In hands-free mode, check that the configured Voice screen and Android assistant shortcut start a call on entry while the overlay preview stays idle. Starting a call should produce one `prewarm` event before the first `transcribe`. The peer checks the complete wake-up payload. Confirm there is no extra conversation entry or audio. A second turn in the same call should leave the count unchanged. Switch models to check that the new destination starts with pre-warm off.

The peer checks the WAV format and returns fixed transcripts in sequence. It does no speech recognition. The first turn exercises an approved calculator call and a spoken result. The second shows the route panel. Interrupt during speech, inspect history and try another turn. Look for `transcribe`, `calculator-returned`, `panel-returned` and `synthesis`. Test hands-free with non-silent synthetic samples, a quiet gap and a second utterance after playback. Check that capture pauses through playback, then enable **Interrupt by speaking** and try a second utterance during playback. Confirm mute and leaving the app stop capture.

### WebSocket speech

Use a compatible test gateway and a streaming model. Enable **Legacy speech socket** in the speech service, play a sample, save and start a turn-based call. Confirm Android plays the advertised sample rate and returns to listening. The JVM tests also cover multi-phrase delivery on one anonymous connection, incorrect formats, bad sequences and a rejected message.

### Realtime

Select **Realtime** and point its WebSocket service at the test profile. Supply a synthetic model ID such as `Call`. Select push-to-talk, start a new session and hold Beacon during each synthetic utterance, then release it. The fixture requires negotiated 24 kHz mono PCM16, client turn detection and disabled automatic truncation.

Approve the first calculation. During the second reply, interrupt while the peer is still streaming, then send a third turn. Check for `ws-calculator`, `ws-panel`, `ws-cancel`, `ws-truncated` and three `ws-turn` events on one connection. Ending the session should produce `ws-close`. Stop the peer mid-call to verify disconnection. Reconnect explicitly to a fresh session.

Remove the test mapping with `adb reverse --remove tcp:8765` and stop the fixture. Never use it as a general speech service.

## Personal assistant checks for v0.2.1

Use synthetic details in a dedicated profile. Leave YOLO off. Test with function support enabled on the model and no gateway tools. Check each permission prompt against the target and arguments. A request that is declined should leave no new task, note, notification or external action. Use the test fixtures in CI so the release checks never depend on a public service or a private model.

| Exercise | What to check |
| --- | --- |
| Install the signed update over v0.2.0 with a saved reply, calculator result, draft and speech choices | Open offline and confirm all four. Reconnect and send the draft once. Confirm no additional request when choosing **Try assistant tools → Enable tools** and opening **+ → Web search**. |
| Ask for the forecast without a location grant | Expect a question about the town. Provide one and check the place before approval. With a simulated approximate position and permission, check that the forecast shown to the model omits coordinates. |
| Describe a London train that carried letters and ask for its ride duration | Review the keywords. Open the museum's result and check the duration against the excerpt. Check that a navigation link is distinguishable from a page that was actually read. |
| Ask about a pushchair and evacuation, then reopen the conversation | Look for evidence for each part. Disable index search, request only saved passages and check that the later lookup uses existing material. A direct page read requires separate permission. |
| Restrict a search to a domain and try a recent news search | Check the hostname of every result and inspect publication dates separately from the retrieval time. |
| Return a simulated rate limit with no other action or source | Expect a clear failure. Reviewing the search should restore the proposed terms without contacting either provider. Try a second utterance in the same voice call. |
| Choose a single read-only MCP tool | Verify the exact address and schema. Reject a call, allow a new request once, and change the fixture definition. Confirm it requires review again. |
| Save a test note, add and complete a shopping item, and schedule a reminder | Check the data in **+ → Notebook**. Reboot the test device, open the reminder notification, snooze, then mark it done. Android inexact alarms can arrive late. |
| Record cold launches on first run and with a saved chat | Step through the recording. The copper mark should lead into the first screen once. After the form or messages appear, the splash should never cover them again. Repeat with reduced motion. |
| Launch the assistant from Home, then switch to typing | The Beacon should remain centered as it starts. Typing or dismissing releases the microphone. Repeat after a cold start and with animations disabled. |

The web research tests move a sample answer across every window offset in a provider snippet and a local passage. They check both orders of the search words and the answer, separated terms, emoji boundaries and the original letter case. These checks measure what the reader preserves. The live exercises above check whether the assistant found an appropriate source.

The [v0.2.1 digest](../releases/v0.2.1.sha256) identifies the signed artifact. Release checks include a clean install, an in-place upgrade from v0.2.0 and Android assistant role checks on a disposable Android 14 emulator. The automated matrix uses separately built debug APKs on Android 12, 14 and 17.

## Historical release coverage

The v0.1.4 suite covered WebSocket speech, hands-free voice, managed gateway catalogs and on-device MCP. It includes eight Python tests for publishing and UI automation, 80 JVM tests and 14 instrumentation tests per Android version. Run the instrumentation suite on API 31, 35 and 37. Let initial Android setup finish before starting the suite. A system dialog can take focus away from the app during a test.

Check the signed APK separately with the commands above. The smoke test refuses an existing installation and prints the digest. For an upgrade test, install the older APK first on a separate emulator.

The v0.1.1 checks include six release tests, 54 JVM tests and ten instrumentation tests on each of API 31, 35 and 37. The signed package was also installed separately for the black-box checks. The network permission on API 37 was tested on a LAN in addition to the loopback tests. See [gateway and fixture results](capabilities.md) for the distinction between actual inference and scripted peer events.

A test emulator cannot establish physical microphone quality, echo cancellation, Bluetooth routing, hardware shortcuts, GrapheneOS behavior or accessibility with a real screen reader. Those remain handset checks. Fixture response times measure the harness and client, including any manual approval.
