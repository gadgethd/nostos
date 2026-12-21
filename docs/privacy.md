# Privacy and networking

## Where data goes

| Action | Data leaving the app |
| --- | --- |
| Open Nostos, search local history, choose an existing chat or read a saved catalog | None. There is no automatic refresh, sync, analytics or crash upload. |
| **Find models** or **Refresh services & models** | One read of the configured model list. If enabled, **Legacy gateway catalogs** can also read anonymous metadata under `/api` on that same server. |
| **Test services** or **Test again** | The selected service checks send short synthetic text, generated test audio or a WebSocket session request. They use the chosen routes, models and credentials. They do not send chat history, use the microphone or enable tools. |
| Send or regenerate | The selected model ID, chat history, included files, instructions, controls, tool definitions and relevant tool results go to that chat's server. Responses requests set `store` to false. Server retention and remote actions remain under the operator's control. |
| Composer microphone | By default Nostos requests Android's on-device recognizer and reports if it is unavailable. With **Use transcription server** on, Nostos sends a recording to the configured transcription endpoint instead. Either path returns an editable draft. |
| **Test listening** | The meter measures microphone levels locally and sends no audio. |
| Turn-based voice | Captured WAV to the selected transcription service. The resulting text goes to the current conversation. Speakable reply text goes to the selected synthesis service. If enabled, review happens after recognition and before sending to chat. |
| Pre-warm chat model | Optional once per turn-based call, after microphone permission and audio focus. Sends “Hi” and the chosen model ID to the chat server with that profile’s credential and a one-token output limit. No audio, history, instructions, attachments or tool definitions are included. |
| WebSocket speech | Optional in turn-based mode. Sends the finished reply or sample, selected model and voice to `/api/tts/stream` on the speech server. This separate opt-in allows that path outside `/v1` with the same scheme security, host and port. The client omits the API key. A provider change resets the option. |
| Preview speech | A fixed sample sentence and selected synthesis settings go to the speech service. The microphone remains closed. |
| Realtime | Live audio frames, configured session settings, instructions, tool definitions and available completed dialogue go to the selected WebSocket server. Restoring a conversation omits files, earlier tool calls, missing transcripts and incomplete answers. |
| Calculator or panel | The result or display receipt goes to the current model. Taps send nothing. The last option explicitly chosen is included once with the next message. A server highlight never counts as a user selection. |
| Read web pages or Wikipedia | When allowed, the phone sends a single HTTPS page request to the selected address, including its path and query. The site sees the device’s network address and app user agent. A text excerpt, source URL and selected links go to the current model and remain in the chat. |
| Search this chat’s pages or check local time | The lookup runs on the phone. The current model receives the matching excerpts or device time with UTC offset. |
| External MCP | Reviewing the service contacts it. An enabled, authorized call sends validated arguments to the external tool. Its text result is supplied to the conversation as untrusted tool data. |
| Spoken approval | A short approval question goes to the configured speech server. If you answer aloud, a short capture goes to the transcription service. A tap can answer without a spoken response. |
| Replay or regenerate speech | Saved speech plays locally. Generating speech from text sends that text to the configured speech service and can sound different from the original. |
| Copy, attach or export | Android’s clipboard or a document provider receives the chosen data. A provider may be cloud-backed. Select a local destination for offline export. |

### Service discovery

Typing an address, opening settings, using a cached picker and saving a profile send nothing. **Find models** and **Refresh services & models** request `GET models` under the API prefix, or the exact URL set for model discovery in Advanced. Metadata may describe roles, voices or model features. It cannot redirect requests or initiate inference. A failed lookup or names-only list leaves manual IDs available.

**Legacy gateway catalogs** starts off on new profiles. Enabling it for a supported managed gateway at exactly `/v1` allows anonymous metadata reads on the identical scheme, host and port. The model server’s bearer key stays out of these requests. A custom discovery route disables this extension.

- `GET /api/media-catalog` supplies speech engine keys, voice bindings and transcription status. A missing route allows one fallback to `GET /api/capabilities` for `models.media`.
- `GET /api/docs/reference` supplies specific method and route pairs and the local streaming request schema. A wildcard path supplies no protocol evidence. If the reference is unavailable, valid catalog entries remain manual candidates with an unconfirmed synthesis route. Examples, prose, tool descriptions and remote references cannot trigger network requests.

Nostos never scans a subnet or other ports, follows catalog URLs, or fetches external schema references. A missing list leaves manual configuration available. Successful voice requests can add a model or voice ID to that profile’s local catalog. The app stores the ID and role without retaining the audio or response body as discovery evidence.

There is no model download or on-device inference engine in the app. Network requests require a reachable service. A foreground text request can finish after switching apps. Nostos does not schedule retries, start a recording service, or automatically resume an interrupted call. Cancelling a request cannot recall content already received by another server.

## Network boundary

Every service has its own optional route, LAN trust and API key. Restoring one default reuses the profile route and key for that service. A different destination never receives an existing credential automatically. Changing a chat destination creates a separate profile so existing chats can stay where they started. When you explicitly branch to a different server, review the destination before carrying over context. Opening the branch does not send a message. A Realtime handoff between different destinations prompts before transferring conversation history. Cancelling leaves the history and pending choice on the device.


- Enter an HTTPS base URL including its API prefix. Realtime appends `realtime` and uses the corresponding secure WebSocket upgrade. The client uses system certificate authorities, hostname checks, direct connections and no redirect following. There is no HTTP downgrade or trust-all switch.
- For a trusted network, enter an HTTP base URL with a **literal** RFC 1918 IPv4 address, an IPv6 unique local address, or loopback. Approve **Trust unencrypted LAN** on that exact profile. Public addresses and DNS names require HTTPS. HTTP and WS expose messages, documents, speech and bearer tokens to anyone able to observe or change the traffic. A private address alone does not establish trust.
- Android’s static XML cannot enumerate private addresses supplied at runtime. The release allows cleartext at the platform configuration layer. This produces a lint warning. The shared [transport](../app/src/main/java/dev/nostos/net/Transport.kt) parses the profile, checks the opt-in and validates the scheme, literal address, port and encoded base path again at request time. This includes speech, WebSocket and MCP calls. Automatic proxying, redirects and connection retries are off. Posted bodies are single use. New network features must pass through this boundary.
- Editing a base address clears the LAN opt-in, catalog and typed key. Changing servers clears the previous server’s model ID. Switching voice services clears that service’s model and voice overrides. Saving a changed base or protocol creates a separate profile. Existing chats remain bound to their original profile and model. Authority and path are included when binding credentials. **Hide server addresses** uses distinct endpoint names for the conversation, voice and assistant headers. Connection settings and detailed destination pickers can still show full addresses.
- On Android 17 and newer, allow **Nearby devices** for local network access through the endpoint editor or **Settings → Allow local network access**. If denied, use the app’s permission page in Android Settings. Network permission and the HTTP opt-in are separate. If your OS exposes an additional Network permission, check it as well. See [Android local network protections](https://developer.android.com/privacy-and-security/local-network-permission).

### Public page reads

Web tools start off. With YOLO off, review each address before a page request. Turning YOLO on automatically approves every enabled action in that profile, including external network access. A chat can restrict those grants. It cannot enable an action that the profile blocks. Check the whole path and query, which can disclose private information. Nostos rejects URL user credentials, common secret query fields, custom ports, non-HTTPS schemes, local names, IP literals and non-public DNS answers. It cannot recognize every private value in a URL. It sends no profile credentials, cookies, referrer, custom user headers or request body. The connection uses a separate pool, platform certificate checks, no redirect following and a 15-second network timeout.

HTML is parsed as text in the app. Scripts, forms, images and links do not run or load. Sites can still supply misleading or malicious text. Tool output remains untrusted. Each additional read is a separate action subject to the same profile and chat controls. A tool receipt includes the approved URL, arguments and excerpt. Treat subsequent chat turns and branches as sharing that history with the model. Clearing the conversation removes its receipts from the app database. Branches retain their own copies.

## Local storage

- Chats, tool records, transcripts, selected attachments, drafts and preferences are in app-private SQLite. They rely on Android’s sandbox and device storage encryption. The database has no separate password. Uninstalling or clearing app storage removes the local history. Deletion does not promise forensic erasure.
- API credentials use individual AES-GCM keys in Android Keystore. Ciphertext is stored separately in the no-backup directory. The chat database has random references. Backups and device transfer are disabled in the manifest and extraction rules. The app never sends credentials as prompt content.
- Markdown export includes the conversation title, visible message text, status and tool names with stages. Credentials, system instructions, endpoint configuration, draft text, tool arguments, tool results, attachment blobs and audio are omitted. Anything typed or echoed inside a message is still message text. Review it before sharing.
- Android’s document picker grants access to a selected file. There is no broad storage permission. Images are decoded, orientation-corrected and re-encoded as JPEG to remove metadata. Text and PDFs can contain their own identifiers. A local copy becomes part of the draft and history.
- Assistant speech is kept in an app-private, no-backup directory for offline replay. **Privacy & data** shows usage and lets you adjust the limit (initially 256 MiB). When the limit is exceeded, the oldest saved audio goes first. Deleting audio preserves the transcript and attachments. Deleting a chat also removes its recordings.
- Temporary conversations remain in memory while switching between voice and text. They are excluded from history, search, Markdown export and the audio archive. Ending one or losing the process discards the local conversation. The camera can create a temporary cache file for an explicit photo. Android, external pickers, input methods and servers can keep their own copies.
- Errors are mapped to short descriptions. There is no raw HTTP logger, WebView, script execution, background listener or third-party telemetry SDK. Recent-app previews start hidden. On Android 12 the secure window flag also blocks ordinary screenshots while this protection is active. On newer versions, hiding recents does not prevent ordinary screenshots.

## Voice and assistant

Home and the assistant setup preview keep the microphone off. When hands-free is selected, opening a configured voice conversation or invoking the selected Android assistant starts a call. Choosing the assistant role may prompt for microphone access. Granting that setup request leaves capture off. Android microphone permission is required. Capture pauses during replies unless you enable **Interrupt by speaking**. Push-to-talk captures while pressed. Hands-free uses local energy detection with a configurable floor, pre-roll and end-of-speech delay. Noise or acoustic feedback can trigger it. Use push-to-talk in a noisy room. Mute discards a pending capture. Leaving the foreground or losing audio focus ends the call. Microphone audio is held in memory for processing and is never archived. Typing instead, leaving the call or dismissing the overlay stops capture and playback.

Pre-warm starts off for each endpoint and model. When enabled, it also runs for calls started automatically by opening Voice or invoking the assistant shortcut. Starting a call can incur a charge even if you say nothing or discard the transcript. The app ignores the response content, never executes tools from it and keeps it out of local history. Enable it only for a model where an extra greeting is appropriate. Remote agents may have their own state, tools and retention policies.

The wake-up request runs alongside capture and transcription. The client cancels any outstanding attempt before sending the real chat request, on a discarded turn, mute, interruption, focus loss, call end or after 30 seconds. There is no periodic keep-alive or retry. The server can still finish a cancelled request. If the server rejects the limit, you can continue the call.

If playback stops early, history marks the answer interrupted. Turn-based history retains completed tool receipts but replaces unplayed answer content in future requests with an interruption notice. Realtime cancels generation when applicable and truncates the current audio item using playback progress. If the peer does not confirm truncation, Nostos refuses to commit the next turn to that session.

Realtime asks the server to disable automatic context trimming. A server that omits that confirmation stops at setup unless you enable **Allow unconfirmed context limit** for that route and model. With this option, the server may shorten history without warning. A server explicitly reporting automatic trimming is still rejected.

The [assistant activity](../app/src/main/java/dev/nostos/AssistantActivity.kt) uses Android’s assist intent. It rejects locked-screen launches, discards originating extras and ignores screen contents. It does not require overlay, accessibility, contacts or notification access. There is no wake word. Android controls the gesture and which assistant is selected.
