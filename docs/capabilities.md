# Compatibility

Nostos treats each server and model as a separate target. In the model picker, **Reported by server** lists advertised properties. **Observed in this app** is local evidence from completed calls. An accepted optional field can still be ignored. An audio-input model need not synthesize speech or handle Realtime.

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
