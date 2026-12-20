# Privacy and networking

## Where data goes

| Action | Data leaving the app |
| --- | --- |
| Open Nostos, search local history, choose an existing chat or read a saved catalog | None. There is no automatic refresh, sync, analytics or crash upload. |
| Save a new server with **Discover on save**, discover manually or refresh | Read-only catalog requests under the chosen base path. Each uses that destination’s bearer credential if configured. No messages, recordings or model wake-up requests. |
| Send or regenerate | The selected model ID, chat history, included files, instructions, controls, tool definitions and relevant tool results go to that chat's server. Responses requests set `store` to false. Server retention and remote actions remain under the operator's control. |
| Turn-based voice | Captured WAV to the selected transcription service. The resulting text goes to the current conversation. Speakable reply text goes to the selected synthesis service. If enabled, review happens after recognition and before sending to chat. |
| Pre-warm chat model | Optional once per turn-based call, after microphone permission and audio focus. Sends “Hi” and the chosen model ID to the chat server with that profile’s credential and a one-token output limit. No audio, history, instructions, attachments or tool definitions are included. |
| Preview speech | A fixed sample sentence and selected synthesis settings go to the speech service. The microphone remains closed. |
| Realtime | Live audio frames and configured session settings go to the selected WebSocket server. Calls do not import prior text chats. |
| Calculator or panel | The function acknowledgment or result goes to the current model. Panel choices stay local. |
| Approved MCP | Review contacts the configured service. After approval the external tool receives validated arguments. Its text result is supplied to the conversation as untrusted tool data. |
| Copy, attach or export | Android’s clipboard or a document provider receives the chosen data. A provider may be cloud-backed. Select a local destination for offline export. |

### Service discovery

A new server defaults to discovery on save. You can switch it off before saving. Typing an address, opening a saved picker and selecting a cached model send nothing. A manual lookup in the same editor is reused on save until the destination or key changes.

Discovery starts with `GET models`. A missing index can still lead to a voice-only catalog. A denied key, redirect, network failure or timeout on that initial request stops discovery. Up to nine additional read-only metadata requests can run, at most three at a time.

| Purpose | Paths relative to the exact API base |
| --- | --- |
| API descriptions and audio model index | `openapi.json`, `audio/models` |
| Service model lists | `audio/transcriptions/models`, `audio/speech/models`, `realtime/models` |
| Voice names | `audio/voices`, `audio/speech/voices`, `realtime/voices`, `voices` |

Nostos never scans a subnet or other ports, follows catalog URLs, or fetches external schema references. A missing list leaves manual configuration available. Successful voice requests can add a model or voice ID to that profile’s local catalog. The app stores the ID and role without retaining the audio or response body as discovery evidence.

There is no model download or on-device inference engine in the app. Network requests require a reachable service. A foreground text request can finish after switching apps. Nostos does not schedule retries, start a recording service, or automatically resume an interrupted call. Cancelling a request cannot recall content already received by another server.

## Network boundary

- Enter an HTTPS base URL including its API prefix. Realtime appends `realtime` and uses the corresponding secure WebSocket upgrade. The client uses system certificate authorities, hostname checks, direct connections and no redirect following. There is no HTTP downgrade or trust-all switch.
- For a trusted network, enter an HTTP base URL with a **literal** RFC 1918 IPv4 address, an IPv6 unique local address, or loopback. Approve **Trust this LAN endpoint** on that exact profile. Public addresses and DNS names require HTTPS. HTTP and WS expose messages, documents, speech and bearer tokens to anyone able to observe or change the traffic. A private address alone does not establish trust.
- Android’s static XML cannot enumerate private addresses supplied at runtime. The release allows cleartext at the platform configuration layer. This produces a lint warning. The shared [transport](../app/src/main/java/dev/nostos/net/Transport.kt) parses the profile, checks the opt-in and validates the scheme, literal address, port and encoded base path again at request time. This includes speech, WebSocket and MCP calls. Automatic proxying, redirects and connection retries are off. Posted bodies are single use. New network features must pass through this boundary.
- Editing a base address clears the LAN opt-in, catalog and typed key. Changing servers clears the previous server’s model ID. Switching voice services clears that service’s model and voice overrides. Saving a changed base or protocol creates a separate profile. Existing chats remain bound to their original profile and model. Authority and path are included when binding credentials. **Hide server addresses** uses distinct endpoint names for the conversation, voice and assistant headers. Connection settings and detailed destination pickers can still show full addresses.
- On Android 17 and newer, allow **Nearby devices** for local network access through the endpoint editor or **Settings → Allow local network access**. If denied, use the app’s permission page in Android Settings. Network permission and the HTTP opt-in are separate. If your OS exposes an additional Network permission, check it as well. See [Android local network protections](https://developer.android.com/privacy-and-security/local-network-permission).

## Local storage

- Chats, tool records, transcripts, selected attachments, drafts and preferences are in app-private SQLite. They rely on Android’s sandbox and device storage encryption. The database has no separate password. Uninstalling or clearing app storage removes the local history. Deletion does not promise forensic erasure.
- API credentials use individual AES-GCM keys in Android Keystore. Ciphertext is stored separately in the no-backup directory. The chat database has random references. Backups and device transfer are disabled in the manifest and extraction rules. The app never sends credentials as prompt content.
- Markdown export includes the conversation title, visible message text, status and tool names with stages. Credentials, system instructions, endpoint configuration, draft text, tool arguments, tool results, attachment blobs and audio are omitted. Anything typed or echoed inside a message is still message text. Review it before sharing.
- Android’s document picker grants access to a selected file. There is no broad storage permission. Images are decoded, orientation-corrected and re-encoded as JPEG to remove metadata. Text and PDFs can contain their own identifiers. A local copy becomes part of the draft and history.
- Errors are mapped to short descriptions. There is no raw HTTP logger, audio archive, WebView, arbitrary script execution, background listener or third-party telemetry SDK. Recent-app previews start hidden on Android versions that support the per-activity setting. This does not block ordinary screenshots.

## Voice and assistant

The microphone opens only in a user-started call. Push-to-talk captures while pressed. Hands-free uses local energy detection with a configurable floor, pre-roll and end-of-speech delay. Noise or acoustic feedback can trigger it. Use push-to-talk in a noisy room. Mute discards a pending capture. Leaving the foreground or losing audio focus ends the call. Audio samples are held in memory for processing and playback.

Pre-warm starts off for each endpoint and model. Opening the assistant or voice screen does not trigger it. Starting a call can incur a charge even if you say nothing or discard the transcript. The app ignores the response content, never executes tools from it and keeps it out of local history. Enable it only for a model where an extra greeting is appropriate. Remote agents may have their own state, tools and retention policies.

The wake-up request runs alongside capture and transcription. The client cancels any outstanding attempt before sending the real chat request, on a discarded turn, mute, interruption, focus loss, call end or after 30 seconds. There is no periodic keep-alive or retry. The server can still finish a cancelled request. If the server rejects the limit, you can continue the call.

If playback stops early, history marks the answer interrupted. Turn-based history retains completed tool receipts but replaces unplayed answer content in future requests with an interruption notice. Realtime cancels generation when applicable and truncates the current audio item using playback progress. If the peer does not confirm truncation, Nostos refuses to commit the next turn to that session.

The [assistant activity](../app/src/main/java/dev/nostos/AssistantActivity.kt) uses Android’s assist intent. It rejects locked-screen launches, discards originating extras and ignores screen contents. It does not require overlay, accessibility, contacts or notification access. There is no wake word. Android controls the gesture and which assistant is selected.
