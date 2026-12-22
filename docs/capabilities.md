# Compatibility

## Configuring a server

Paste one API address, including its prefix, and choose **Find models**. A bare host uses `/v1` unless **Use root paths** is set. A custom prefix such as `/demo/v1/` is retained. Standard discovery queries the configured model list once. Discovery never sends a chat, a recording or a tool call. Only enable **Legacy gateway catalogs** for a gateway that implements those additional metadata routes.

The server may provide supported endpoints, model roles, defaults, voices, context size and controls. **Reported** means the server made a claim. A name match is only a suggestion. **Used here** requires a successful request. Verify each service separately. A chat model that accepts audio does not necessarily implement a transcription route, speech synthesis or Realtime.

If discovery returns names alone, tap the appropriate role and review the choices. For a server without a catalog choose **Enter models manually**. Leave unavailable services off. Separate servers, route overrides and credentials are optional. Changing the default does not move existing conversations to that server.

## What Test checks

Open **Test services** or run an individual check during setup. These optional requests send short synthetic inputs. Tests do not include your conversation, tools, personal instructions or microphone. They can consume server resources. Opening the results later is passive. A service’s current result is tied to the tested configuration.

| Service | Default route relative to the prefix | Evidence for a pass |
| --- | --- | --- |
| Discovery | `models` | Read a nonempty catalog. |
| Chat Completions | `chat/completions` | Received text. Results distinguish SSE from a plain response. |
| Responses | `responses` | Received text from the independent Responses route. |
| Transcription | `audio/transcriptions` | Received a nonempty transcript. The test cannot assess accuracy. |
| Chat audio | `chat/completions` | Received text for a synthetic audio attachment. |
| Speech | `audio/speech` | Received decodable audio. First data time and sample rate describe the stream. Use preview to check playback. |
| Realtime | `realtime` over WebSocket | Negotiated the session, committed input and received a completed audio response. |

The optional **Legacy speech socket** replaces the HTTP speech request only when explicitly selected. It sends finished text for synthesis and does not create a Realtime conversation. There is no automatic retry via another model, service or protocol. See [voice checks](testing.md#turn-based-voice).

**Split long replies** works with HTTP speech. It divides lists or longer passages at natural breaks and streams the parts in order. The usual total text and audio limits still apply. Playback stops on a failed part or a format change. The server may pause between parts or charge for each request. A successful short sample doesn't establish whether long replies will play.

If an unsplit HTTP speech request returns 413 or 500 before audio starts and the text can be divided, the call stops and offers **Hear reply in parts**. Confirm the request count to play the same answer once. This leaves the microphone off and does not repeat chat or tool requests. **Restart call** opens a new voice session in the conversation. A server error alone cannot establish whether the text was too long.

Realtime service checks cannot establish how an interruption will be handled. To verify it, interrupt a spoken reply mid-sentence, then ask another question. A server can accept `response.cancel` and reject `conversation.item.truncate`. **Cancel without trimming** is a separate, default-off setting for that case. Enable it only if you accept the possibility that later replies may depend on unheard words. Turn it off when the server confirms audio trimming. See [privacy](privacy.md).

## Personal assistant in v0.2.1

The phone supplies tool definitions and executes approved requests. A chat server needs native function calling and support for a subsequent turn containing the tool result. Realtime additionally needs function-call events and function-call outputs. A server that ignores the definitions can still answer ordinary questions. You can check the search service directly through **+ → Web search** without using the model.

| Check | What worked |
| --- | --- |
| Weather | Android looked up a named town. With approximate permission and a simulated location it also requested a local forecast without returning coordinates in the forecast result. |
| Research | Given a vague description of a London postal railway, the model asked the phone to search and open a museum page. The answer reported the ride time in the returned passage. |
| External MCP | The Android app discovered Microsoft Learn, enabled a single reviewed search tool, asked for permission and used its returned documentation in an answer. |
| Notebook | Four consecutive turns saved a note, added a shopping task, retrieved the note and completed the task. |
| Reminders | An Android notification survived rescheduling across a reboot. The snooze appeared about two minutes late in one run. Marking the task done cancelled its reminder. |
| Voice | Turn-based and Realtime calls with synthetic microphone input used a live model and played responses on Android. The system assistant shortcut handled a hands-free weather request and returned to the launcher. |

These checks used an isolated emulator, synthetic requests and live services. They establish behavior for the tested configurations. They cannot establish the accuracy of every model, physical microphone behavior or the availability of third-party websites. For a server that omits its context policy, review **Allow unconfirmed context limit** before deciding to retry. Nostos keeps an explicit conflicting policy blocked.

## Historical compatibility records

The tables below describe earlier releases and test configurations. They do not predict the state of a current gateway. A past WebSocket refusal, in particular, does not establish why another server or a newer build might fail.

## How to read the results

- **Documented** means a public protocol reference describes the feature. The server must implement it.
- **Verified** means the test gateway produced usable protocol events, a checked result or playable audio with synthetic input.
- **Fixture** means a local test peer or protocol test exercised the client. Gateway compatibility is unverified.
- **Rejected** means the tested combination returned a specific error or an incompatible response.
- **Unknown** covers untested combinations, timeouts and results that do not establish support.

The gateway's documentation and OpenAPI paths under the supplied prefix returned HTTP 200 with error envelopes. Discovery returned a usable catalog. Model labels below are anonymous. Tests used selected loaded profiles. A listing on its own only established discovery.

## New in v0.1.2

| Check | Result |
| --- | --- |
| Managed gateway layout | Verified. With **Gateway catalogs** enabled, the app identified chat choices, the preferred model, transcription status, speech models and engine-specific voices from the same server. Metadata alone does not establish working inference. |
| Speech selection | Verified. IDs from a separate streaming schema can be selected and retained for testing. Synthesis still uses the configured speech route. Transcription backend names and streaming aliases can differ from valid request IDs. |
| Built-in MCP | Fixture model on Android with public HTTPS pages. The phone read HTML and an English Wikipedia article after approval. A later turn found a saved excerpt after relaunch. The assistant used the clock. |
| Tool use during voice | Fixture voice services and model on Android. A two-turn call with synthetic microphone input read an approved public page and searched the excerpt locally on the next turn. Only the final answers reached speech synthesis. The fixture supplies deterministic transcripts. |

## Discovery in v0.1.1

| Check | Result |
| --- | --- |
| Shared address and model list | Verified on the gateway. A single prefixed address supplied text candidates and alternate audio-input profiles. The picker also exposes unclassified IDs. |
| Dedicated speech, transcription or Realtime catalogs | Fixture. The gateway returned error envelopes on the additional metadata paths. Working APIs can have no listing. |
| Remember an unlisted speech model | Verified on the gateway. Playing a valid sample added the chosen ID to the local speech list. Refreshing the text catalog retained that ID. |
| Structured model roles and separate voice names | Fixture. The client reads typed models, service-specific lists, and recognized OpenAPI 3 operations and enums. External references are ignored. |
| No advertised model or route | Unknown. Name matches and alternate profiles stay labelled. Use a manual ID and verify the result. No generation, synthesis or WebSocket call is made by discovery. |

The following protocol checks include results from the v0.1.0 release. They record capabilities observed during testing, which may differ after a server configuration change.

## Model-level checks on the gateway

| Check | A | B | C | D |
| --- | --- | --- | --- | --- |
| Chat Completions, streamed answer and multi-turn context | Verified | Verified | Verified | Unknown, timeout |
| Chat function call, matching result ID and final answer | Verified | Verified | Verified | Unknown |
| Chat usage, cached token fields and reasoning signals | Verified | Verified | Verified | Unknown |
| Cancel an in-progress Chat stream at the client | Verified | Verified | Unknown | Unknown |
| Responses streaming, history with typed assistant output, tool round trip and client cancellation | Verified | Rejected | Rejected history, other checks unknown | Unknown |
| Chat image input and inline WAV audio input | Verified | Unknown | Unknown | Unknown |
| Pre-warm with a one-token reply limit on Chat and Responses | Verified | Unknown | Unknown | Unknown |
| Native on-screen comparison tool | Verified | Unknown | Unknown | Unknown |
| Strict JSON schema on Chat | Unknown | Unknown | Rejected | Unknown |

A accepted Responses history using typed message items and `output_text`. A less specific history shape received HTTP 400. B and C returned an unknown token-parameter error on their tested Responses requests. C also failed with the client limit omitted. Nostos never automatically switches protocols. Responses on A included usage, cached tokens and reasoning events. Dedicated reasoning summaries were tested with fixtures. The app discards separate raw reasoning fields.

A correctly identified synthetic image content and accepted audio despite conservative catalog metadata. Audio transcription accuracy varied, including mistakes in numbers and operations. In the Android app, a capped panel request exhausted its output limit. A new request with a larger limit and a compatible template option produced a table, two local options and a final answer. This does not establish which individual setting influenced that outcome.

A reported one output token for each fixed pre-warm request, using `max_tokens` for Chat and `max_output_tokens` with `store: false` for Responses. Its catalog entry indicated an already loaded model. These checks establish request compatibility only. Loading time, cache reuse and contention with transcription depend on the server.

Closing the HTTP stream verifies local cancellation. Server compute and any already dispatched remote effects can continue. A cached token count may be zero. These observations are specific to the selected profiles and time of testing.

## Service-level checks

| Feature | Evidence | Consequence |
| --- | --- | --- |
| Read model IDs | Verified from the prefixed `models` route | Manual entry and saved catalogs also work offline. |
| Speech synthesis | Verified via `audio/speech` with an explicitly selected model and PCM16 WAV at 48 kHz | Supply the exact synthesis model ID. Preview it before a call. Model discovery did not establish a speech catalog. |
| Streaming speech output | Verified on Android with a compatible gateway | The assistant played mono PCM16 at 48 kHz from `/api/tts/stream` and resumed listening. This socket receives text. It does not accept microphone audio. |
| File transcription | Inconclusive | One request succeeded at the HTTP layer. Subsequent attempts failed with HTTP 500 and a server memory error. No reliable recognition claim for that route. |
| Split turn-based voice | Verified on Android | A separate, locally hosted offline recognizer, gateway chat, an approved calculator call and gateway synthesis produced spoken answers across turns. The recognizer ran outside the app. |
| Turn-based with all inference on the gateway | Verified on Android, with limitations | A Chat audio request handled transcription, then chat called the calculator and speech played. Recognition errors and a disconnect occurred during testing. Review transcripts. |
| Realtime WebSocket on gateway | Upgrade rejected with HTTP 403 | Availability and required authorization remain unknown. Voice over HTTP is labelled Turn-based. |
| Realtime with a separate compatible peer | Fixture | Negotiated bidirectional PCM, multiple turns, input and output transcripts, calculator, panel, cancellation, playback truncation and a fresh connection. |
| Remote file listing | Rejected | The listing path returned an error envelope. Nostos sends selected files inline. There is no remote file manager. |
| Inline text, PDF, structured options and reasoning summaries | Fixture | Request shape, validation and display paths tested. PDF requires Responses. Strict schema requests are forwarded, with no local schema-conformance guarantee. |
| Server-managed tools | Fixture | Reported tools and supported server call events are shown. The server controls their execution. |
| External MCP | Fixture | Explicit connection, discovery, schema review, per-chat enablement, approval, denial and replay protection. |
| Physical audio routing and OS variants | Unknown | Emulator tests do not establish headset, microphone, echo cancellation or hardware shortcut behavior on a handset. |

## Protocol references

The client implements subsets of [Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create), [Responses streaming](https://developers.openai.com/api/docs/guides/streaming-responses), [function calls](https://developers.openai.com/api/docs/guides/function-calling), [file transcription](https://developers.openai.com/api/docs/guides/speech-to-text), [speech synthesis](https://developers.openai.com/api/docs/guides/text-to-speech) and [Realtime conversations](https://developers.openai.com/api/docs/guides/realtime-conversations). These references describe the wire formats. The gateway results above come from separate tests.

See [privacy and network boundaries](privacy.md), [tool contracts](tools.md) and [test methods](testing.md).
