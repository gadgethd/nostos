# Verifying Nostos

All checked-in fixtures run locally with synthetic inputs. Keep credentials, real conversations, personal files, recorded audio and real server addresses out of tests. Use a dedicated, unlocked English phone emulator. The Android test runner has a separate database.

## Emulator setup

For the Android 17 system image, verify that the AVD’s `target` matches the SDK image version before starting it. In our tests an older command-line tool wrote `target=android-0` for an Android 37.0 image. Android booted, but the emulator’s graphics driver crashed during system task snapshots. Setting `target=android-37.0` in the stopped test AVD’s `.ini` file resolved it. This setting belongs to the emulator and has no effect on the app’s target SDK.

## Automated checks

Follow the [build guide](release.md) to set up Android and JDK 21. With one test emulator running, use the following commands from the project root.

```sh
python3 -m unittest discover -s tools -p 'test_*.py'
./gradlew :app:lintDebug :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew :app:connectedDebugAndroidTest
```

| Suite | Coverage |
| --- | --- |
| [Release](../tools/test_publish.py) | Simulated draft verification, public and private repositories, changed tags, switched visibility and replaced uploads |
| [Wire](../app/src/test/java/dev/nostos/WireTest.kt) | Prefixed addresses, destination changes, fragmented UTF-8 and multi-line SSE, overlapping tool calls, structured options, reasoning, usage and malformed responses |
| [Discovery](../app/src/test/java/dev/nostos/DiscoveryTest.kt) | Same-base lookup, service metadata and OpenAPI, address shorthand, hidden models, credential isolation, malformed and repeated catalogs, cancellation and old profiles |
| [Gateway](../app/src/test/java/dev/nostos/GatewayTest.kt) | Gateway opt-in, exact origin and path, anonymous catalogs, missing documentation, voice bindings, streaming candidates and rejected metadata |
| [Engine](../app/src/test/java/dev/nostos/EngineTest.kt) | Native continuations, call IDs, cancellation, redirect refusal, denied calls, interrupted audio context and replay prevention |
| [Tools](../app/src/test/java/dev/nostos/ToolTest.kt) | Strict arguments, local panels, MCP negotiation, schema changes, cancellation after dispatch and duplicate suppression |
| [On-device MCP](../app/src/test/java/dev/nostos/DeviceMcpTest.kt) | In-memory sessions, opt-ins, clock, public DNS validation, denied and duplicate requests, inert extraction, boundary words, per-chat search, size limits and cancellation |
| [Voice](../app/src/test/java/dev/nostos/VoiceTest.kt) | Session negotiation, reconnection, playback truncation, noise, focus, transcript review, model-specific pre-warming, stalled and rejected wake-up requests, mute, barge-in, split services, an approved calculation and a fixture page read with reply-only speech |
| [Server setup](../app/src/androidTest/java/dev/nostos/ServiceSetupTest.kt) | One address for every voice role, cached model and voice pickers, separate service refresh, new and existing gateway profiles and unchanged saved choices |
| [Android device tools](../app/src/androidTest/java/dev/nostos/DeviceToolsUiTest.kt) | New-chat defaults, opt-in for an existing conversation, hidden addresses, URL approval before network access, denial, time and empty local search |
| [Android](../app/src/androidTest/java/dev/nostos) | Keystore isolation, migrations, pending message recovery, picker access, image sanitization, local-only navigation, HTTP policy, offline search, branching, separate voice service, persistence of pre-warm settings and assistant isolation |

## Exact signed APK

Download the two release assets into `dist/`. Put `adb`, `aapt` and `apksigner` on PATH. Use an emulator with a hardware keyboard, default display settings, no Nostos release installed and no other reverse mapping on port 8765. Set `ANDROID_SERIAL` to the dedicated emulator listed by `adb devices`.

In one terminal, start the [loopback fixture](../tools/fixture.py). For the optional voice checks also install `espeak-ng` and `ffmpeg` on the development machine.

```sh
python3 -m venv .venv
. .venv/bin/activate
python3 -m pip install -r tools/requirements.txt
python3 -u tools/fixture.py
```

In another terminal, verify the artifact and run the [black-box check](../tools/device_smoke.py).

```sh
python3 tools/verify_apk.py v0.1.4
python3 tools/device_smoke.py dist/Nostos-v0.1.4.apk
```

This installs the APK, verifies a rejected HTTP profile, approves that exact destination and chooses chat, transcription and speech settings from a single server. It checks a streamed reply and usage, approves the calculator, opens an assistant panel and verifies draft isolation. It removes its port mapping, force-stops the app, relaunches offline, reopens the saved conversation and verifies cached Realtime and speech choices. It refuses to overwrite an installation or operate on a physical device. The test app and its synthetic history remain available for inspection.

## Interactive checks

Run `adb reverse tcp:8765 tcp:8765` with the fixture still running. Use the existing **Harbour** profile, or configure HTTP on the numeric IPv4 loopback address, port 8765, path `/demo/v1`, no key, model `Orion`. Approve cleartext for that test address. Keep streaming on for tool calls. Repeat with a separate Responses profile.

- Send `code`, `compare`, `calculate` and `slow` as separate turns. Copy code, change a panel selection, deny a calculation, then stop the long stream. Selection must leave the fixture event count unchanged.
- Send `malformed`, `empty`, `auth` and `context-limit` individually. Inspect the error and retained history. Interrupt a stream by stopping the fixture. Restart it and send a fresh turn. There should be no automatic replay.
- Test the system assistant picker, launch gesture, **+** menu and dismiss button. Try typing with a large font and the keyboard visible. An existing draft should survive a separate assistant invocation.
- Check a wide layout, dark theme, a larger font scale and the order of accessible labels. Verify the destination is still visible before sending.

### Service discovery and upgrades

1. In the editor, enter a host and optional port with no scheme. Check the expanded HTTPS URL. A bare address adds `/v1`, while the example fixture needs its explicit `/demo/v1` prefix. No requests should appear while typing.
2. Choose **Discover services & models** and check the five API routes. Try **Save & set up voice**. Select `Orion`. The only reported transcription model is `Listen`. Pick `Sonata` and `Cove` for speech, then check `Call` and `Wren` in Realtime. All use the same profile.
3. Preview speech with the fixture available. Check that the synthesis model becomes **Used here** and remains available after a refresh. Stop the fixture. Open each picker offline and check that a failed refresh leaves previous choices intact.
4. For an upgrade, install the published v0.1.3 APK on a separate test emulator. Save a conversation, a draft, voice IDs and the pre-warm toggle. Install v0.1.4 over it with `adb install -r`. Check the original settings offline before refreshing and verify the selection after a fresh lookup.

### On-device tools

1. Upgrade a test conversation from v0.1.1. Check that the new tools are off by default. In **Chat controls → Web & device tools** select individual capabilities and tap **Apply to this chat**. Defaults for the next chat are independent.
2. With a tool-capable test model, request a public page. Deny the first attempt and verify no page access. In another turn check the exact proposed URL and approve it once. Check the source and text in the expanded result. Websites receive the path and query. Use only public, non-sensitive test inputs.
3. Restart the app and ask the model to search a distinctive word in that chat’s excerpts. Verify that the result retains the source and no website is contacted. Repeat in an unrelated empty conversation to check isolation.
4. During turn-based voice, request a page and then search that page from the next turn. Verify both tool results and check that speech receives the final answers. Test the assistant separately with the local clock enabled for new chats. The automated fixtures in this repository need no public network access.

### Turn-based voice

Use a fresh fixture process. Choose **Transcriptions** and select the test profile for both services. Use the synthetic speech model `Synth` with **WAV**. Leave transcript review off for this check. First deny the microphone permission, then grant it in Android settings. With the host microphone disabled, feed synthetic speech through the emulator or hold push-to-talk for a second with emulated silence.

For the pre-warm check, turn on **Pre-warm chat model** in **Send to the current chat**, then save. In push-to-talk mode, opening Voice should produce no requests. In hands-free mode, check that the configured Voice screen and Android assistant shortcut start a call on entry while the overlay preview stays idle. Starting a call should produce one `prewarm` event before the first `transcribe`. The peer checks the complete wake-up payload. Confirm there is no extra conversation entry or audio. A second turn in the same call should leave the count unchanged. Switch models to check that the new destination starts with pre-warm off.

The peer checks the WAV format and returns fixed transcripts in sequence. It does no speech recognition. The first turn exercises an approved calculator call and a spoken result. The second shows the route panel. Interrupt during speech, inspect history and try another turn. Look for `transcribe`, `calculator-returned`, `panel-returned` and `synthesis`. Test hands-free with non-silent synthetic samples, a quiet gap and a second utterance after playback. Check that capture pauses through playback, then enable **Interrupt by speaking** and try a second utterance during playback. Confirm mute and leaving the app stop capture.

### WebSocket speech

Use a compatible test gateway and a streaming model. Enable **Stream speech over WebSocket**, play a sample, save and start a turn-based call. Confirm Android plays the advertised sample rate and returns to listening. The JVM tests also cover multi-phrase delivery on one anonymous connection, incorrect formats, bad sequences and a rejected message.

### Realtime

Select **Realtime** and point its WebSocket service at the test profile. Supply a synthetic model ID such as `Call`. Select push-to-talk, start a new session and hold push-to-talk for at least a second per turn. The fixture requires negotiated 24 kHz mono PCM16, client turn detection and disabled automatic truncation.

Approve the first calculation. During the second reply, interrupt while the peer is still streaming, then send a third turn. Check for `ws-calculator`, `ws-panel`, `ws-cancel`, `ws-truncated` and three `ws-turn` events on one connection. Ending the session should produce `ws-close`. Stop the peer mid-call to verify disconnection. Reconnect explicitly to a fresh session.

Remove the test mapping with `adb reverse --remove tcp:8765` and stop the fixture. Never use it as a general speech service.

## Release coverage

The v0.1.4 suite covers WebSocket speech, hands-free voice, managed gateway catalogs and on-device MCP. It includes eight Python tests for publishing and UI automation, 80 JVM tests and 14 instrumentation tests per Android version. Run the instrumentation suite on API 31, 35 and 37. Let initial Android setup finish before starting the suite. A system dialog can take focus away from the app during a test.

Check the signed APK separately with the commands above. The smoke test refuses an existing installation and prints the digest. For an upgrade test, install the older APK first on a separate emulator.

The v0.1.1 checks include six release tests, 54 JVM tests and ten instrumentation tests on each of API 31, 35 and 37. The signed package was also installed separately for the black-box checks. The network permission on API 37 was tested on a LAN in addition to the loopback tests. See [gateway and fixture results](capabilities.md) for the distinction between actual inference and scripted peer events.

A test emulator cannot establish physical microphone quality, echo cancellation, Bluetooth routing, hardware shortcuts, GrapheneOS behavior or accessibility with a real screen reader. Those remain handset checks. Fixture response times measure the harness and client, including any manual approval.
