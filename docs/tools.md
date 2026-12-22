# Personal assistant tools

Nostos runs its tool registry **on the Android device**. The model receives enabled function definitions, proposes arguments, and uses the approved results to answer. The phone handles discovery, validation, consent, direct provider requests, Android actions and local storage. No search, location, calendar or MCP plug-in is needed on the inference gateway. A server that independently runs its own tools still controls those actions. Client permissions apply only to calls handled by Nostos.

## Permissions

Open **Settings → Tools & MCP** for the selected profile, or choose **+ → Tools & MCP** in a chat. New profiles offer search, page reading, weather, conversions, local time, phone actions and notebook tools. **Location, calendar reading and reminder alerts are separate opt-ins.** On upgrade choose **Try assistant tools** to enable the starter set. Declining leaves existing grants unchanged.

Profile changes made from the current chat can also apply to that chat. Other existing conversations retain their choices. **Chat controls** can narrow access but never grant a tool the profile blocks. Each external tool requires a reviewed definition. A model that declares no function support gets no client tools. Manual search, weather and the notebook still work without sending a model request.

**YOLO mode is off by default.** Every action beyond local display asks for a decision, including calculation, clock access, saved-page search and repeated requests. Read the destination and arguments before tapping **Allow once**. In a call you can also say yes or no when prompted. Unclear speech never grants permission. If there’s no decision before the timeout the request is denied.

Tapping **Deny** lets the model continue with a refusal. If Android pauses the chat or the assistant while the prompt is still unanswered, Nostos interrupts the turn. The same applies if you choose **Cancel action and type** or Android silences the recorder while it waits for a spoken decision. Nostos discards the pending approval without sending a decision to the model. Returning to the app cannot approve the old request.

Enabling YOLO for a profile approves **every enabled action** in that profile, including public page requests and external tools that can change data. This applies to chat, voice and the assistant shortcut. Tool grants, argument checks, network restrictions and Android permissions still apply. Turn it off in the same menu to restore the prompts.

## On-device MCP

Six small MCP servers run in-process. Utilities, Web, Live information, Everyday utilities, Phone actions and Notebook use the same [initialization](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle), tool listing and dispatch boundary. No port is opened. Native function calls work in text conversations, turn-based voice, Realtime and Android’s assistant shortcut when the model and endpoint support them.

| Tools | Behaviour |
| --- | --- |
| `calculator`, `local_time` | Arithmetic and the current date and time with UTC offset. |
| `world_time`, `date_math`, `convert_units` | Convert a meeting time between IANA zones, work out dates or convert compatible units. Ambiguous and skipped local times need clarification. |
| `battery_status` | Current battery level and charging state. |
| `get_weather` | Conditions, upcoming hours and up to seven days, metric or imperial. Name a town or postcode, optionally with country. With location enabled, use “here”. |
| `find_places` | Match towns or postcodes to coordinates and time zones. |
| `get_location` | Send a rounded position to the model for a local question. Requires Android approximate location permission and an unlocked foreground activity. |
| `read_agenda` | Read one to seven days of visible calendars in the phone’s time zone. Default to event times and availability. Asking for titles changes both the projection and the approval text. A maximum of 16 events is returned, with an incomplete flag if needed. |
| `set_timer`, `set_alarm` | Request a countdown or the next occurrence of a time in the clock app. The clock may ask for confirmation. |
| `draft_event`, `draft_text`, `draft_email` | Open the calendar or message editor. Review and save or send there. No write access to calendars or direct sending. |
| `open_dialer`, `open_map` | Prepare a number or a place. You place the call or start navigation. |
| `open_app`, `open_settings` | Match a unique launcher label locally, or show one of eight settings screens. The model cannot supply intents, package names as targets, arbitrary components or settings values. |
| `save_note`, `add_task`, `find_items`, `complete_task` | Save or search per-profile items. Marking a task done checks its ID and text. Notebook functions are unavailable in temporary chats. |
| `set_reminder` | Save a timed task with a local notification. Specify a future phone-local `at` time or a delay in `in_minutes`, within one year. |
| `web_search`, `read_web_page`, `lookup_wikipedia`, `search_pages` | Search a live index, read a public page, look up an English article, or find passages in this chat. |

### Search and follow-up questions

Try “What’s the little underground train in London that carried letters? Check the official site for how long it takes.” For deeper questions, ask for a primary source, give a domain, or ask for a comparison with links. The built-in instructions tell the model to start with distinguishing clues, refine weak queries, open relevant sources and identify missing evidence. Results still depend on the model and the index.

- `web_search` sends `query` and optional `site`, `kind` (web or news) and `period` (day, week, month, year or any time) to your selected service. Parallel uses a fixed read-only MCP call. A single search can include up to three related keyword phrases. Each phrase appears in the approval sheet and inherits the same site and date filters. Firecrawl accepts the terms and index filters directly. Nostos also enforces the domain locally and returns up to seven distinct public HTTPS results. Parallel queries include any date constraint and the app excludes undated or out-of-range results when that filter is on. Firecrawl date filters are index hints. Check publication dates, especially for breaking news.
- `read_web_page` accepts `url` and optional `focus` words. The phone fetches up to 2,000,000 bytes of HTML, Markdown or plain text. The reader can follow three same-host HTTPS redirects. It never fetches linked pages, images or scripts on its own. It ranks passages locally and returns up to 4,800 characters of text and five links. A relevant link can come from the site’s navigation, even when the body text does not mention that page. A returned link tells you where to look. Its contents still need a separate read. Sites requiring sign-in or JavaScript may be unreadable.
- `search_pages` works offline. During a turn or voice session it can search up to four recently read page bodies (240,000 characters each). After that it can still search the latest 24 distinct saved excerpts in this chat. Up to five matches return. Focus terms and local passage searches never go to the site. Asking to read the same active page with a new focus can use its phone copy when local passage search is enabled. That review says **Find another passage?** and will never fall back to a network request.
- **Sources** lists actual device results, with opened excerpts separated from search snippets. In text chat, Nostos can turn a short citation into the exact address returned by the tool. Tap an underlined citation to review it locally. Extra links in a generated answer are flagged and stay inactive. Matching a link cannot prove the claim is true. Use **Read on phone** to check a source, follow its links or search the same site. For successful research, open **Sources → Search activity** to inspect the individual requests and results.
- **+ → Web search** also works manually. The selected provider receives your request and IP address. Manual results stay outside model context and chat history.
- **+ → Web search → Page** goes straight to a public address. Paste a link, tap **Review address**, and optionally enter what to look for. **Read on phone** contacts the site directly, even if the search provider is unavailable. See [network boundaries](privacy.md#public-page-reads).

Choose **Settings → Tools & MCP → Search provider** to change the provider for all enabled searches in a profile. New profiles use Parallel. Both providers have keyless limits. Each accepts its own optional API key for higher limits. See [Parallel MCP](https://docs.parallel.ai/integrations/mcp/quickstart) and [Firecrawl search](https://docs.firecrawl.dev/features/search). Account usage may incur charges. A manual search allows a one-off provider choice without changing the profile. If a provider is unreachable, rejects the request or hits its limit, Nostos stops requests to it for that turn. For a search with no evidence or other actions, the phone supplies the failure message and skips the extra model turn. When other lookups succeeded, the model can still use those results. Use **Review search & provider** to reopen the proposed query and filters without sending anything. Choosing a provider never automatically retries the request.

### Notebook and reminders

Open **+ → Notebook** to review or remove items. Regular tasks have no alert. Choose **Add a reminder** for a local notification. Android can delay inexact alarms, especially in power-saving modes. Use the Clock app for time-critical alarms. A notification opens the task with buttons to mark it done or snooze for ten minutes. Completing or deleting the task cancels its alert. Disabling the tool prevents new model requests and keeps existing reminders. Force-stopping the app prevents delivery until it can run again. The receiver checks local tasks on reboot and update without connecting to any server.

## On-screen panels

The built-in `show_panel` displays details while an answer stays brief. It works in text chat, turn-based calls, Realtime and the Android assistant. Use **Chat controls → Interactive panels** to disable it for a conversation. Display is immediate and does not require approval.

A useful agent instruction is “When comparing several options, call `show_panel` with a short Markdown table and selectable details. After it returns, sum up the main difference in one sentence.”

Example arguments with synthetic data

```json
{
  "title": "Walks to the water",
  "markdown": "| Path | Time |\n| --- | --- |\n| Quay | 12 min |\n| Park | 20 min |",
  "choices": [
    {"label": "Quay", "value": "12 minutes", "detail": "A direct route beside the water."},
    {"label": "Park", "value": "20 minutes", "detail": "More shade and a gentler slope."}
  ]
}
```

`title` and `markdown` are required and limited to 100 and 3,600 characters respectively. `choices` is optional and accepts up to six entries. Each entry needs a unique `label`, plus `value` and `detail`. Their limits are 60, 100 and 280 characters. Entire calls are limited to 8,192 characters. Duplicate fields and unknown properties are rejected. See the [schema and parser](../app/src/main/java/dev/nostos/tools/ShowPanel.kt).

Optional `bars` provide up to eight chart entries with a unique label, a non-negative numeric value and a shared unit. A `highlight` can draw attention to an option. A model suggestion never counts as a user selection.

A tool result of `displayed: true` and `selection: "local_only"` acknowledges local display. Tapping an option updates the details immediately without contacting a server. The **last explicit selection** accompanies the next actual user turn once, as data containing the panel title, label and value. Reopening a chat, collapsing a panel or switching between typing and speech does not send anything. An updated panel keeps the choice only if its title, label and value still match. There is no remote image fetch, link activation, HTML rendering or callback.

## Calculator

`calculator` takes numeric `a` and `b` and one of `add`, `subtract`, `multiply` or `divide` in `operation`. With YOLO off, every invocation requires approval. Invalid arguments are blocked and division by zero returns a tool error. The function uses local decimal arithmetic on validated finite inputs. No expression language is evaluated.

## External tools

1. Open **Settings → Tools & MCP** and add an MCP server. Use the full service URL including its path. Enter a bearer credential if required.
2. Choose **Connect & review tools**. This contacts the server for initialization and discovery. Review the descriptions and schemas and approve only tools you intend to use.
3. Choose whether to enable the selection for new chats and the shortcut, the current chat, or neither. Tap **Approve selected tools**. Adjust individual grants later in **Chat controls**. The current chat’s restrictions apply when switching between text and voice.
4. With YOLO off, confirm or deny each external call after inspecting its destination and validated arguments. Descriptions and results come from the other server and can be misleading.

A profile can connect to 12 independent servers and approve up to 64 tools in total. The examples include public transport, exchange rates, museums, language learning and technical documentation. They are optional addresses, with no traffic until review. Servers can change availability, limit calls or require a key. The model sees the reviewed name, description, schema and optional label. Give each server a recognizable label.

The client implements a bounded subset of MCP [Streamable HTTP](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports) and [tools](https://modelcontextprotocol.io/specification/2025-06-18/server/tools). It reads up to eight catalog pages and 64 supported definitions per review. Supported schemas include nested objects, arrays, enums, bounded numbers, strings, booleans and a small set of unions, local enum references and known patterns. Unsupported definitions are skipped. Results are bounded text or structured JSON. No stdio, sampling, resource access, dynamic code loading or OAuth flow is offered.

Reconnecting rechecks the definitions. A changed definition requires a fresh review. Disconnecting removes the key and tool approvals for that server. If a tool fails after dispatch, verify the outcome before trying again.

## Execution and recovery

The client assembles fragments by call or item index, waits for completion and retains provider call IDs. Chat uses tool-role messages. Responses and Realtime use `function_call_output`. A turn allows up to eight calls in four rounds. Web-only research can continue up to six rounds, with only reading tools available after round four. The last response can summarize the evidence without adding more calls. Approvals expire after 90 seconds and external calls time out after 20 seconds.

Before dispatching an external action, Nostos claims a fingerprint (in memory for temporary chats, durable for saved chats) for the turn, destination, tool and validated arguments, then checks the server’s current definition. A cancelled or uncertain action cannot be repeated automatically. Retrying the same turn in a branch carries the original turn identity. Changed arguments and new user turns are separate requests and prompt again when YOLO is off. A lost connection cannot prove what happened remotely. Inspect the service before requesting the action again.

The [registry](../app/src/main/java/dev/nostos/tools/ToolKit.kt) treats external results as untrusted tool data. A remote model may still be influenced by them, so review every proposed consequence.
