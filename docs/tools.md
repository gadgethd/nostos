# Agent tools

A server may run tools within its own infrastructure. Nostos displays catalog entries and supported server events as reported. Those actions remain under server control. The client registry advertises only the allowed local functions and approved external tools for the current conversation. It exposes no shell, general HTTP client, settings editor, file path access or mechanism to install more tools.

## Permissions

Open **Settings → Tools & MCP** for the selected server. You can also reach the tools for a conversation’s server from its **+** menu. Chat controls can narrow the profile permissions. Turning on a new capability in a profile does not grant it to an existing conversation. Each new external tool needs explicit review and a per-chat grant. Models that declare no tool support receive no client functions.

**YOLO mode is off by default.** Every action beyond local display asks for a decision, including calculation, clock access, saved-page search and repeated requests. Read the destination and arguments before tapping **Allow once**. In a call you can also say yes or no when prompted. Unclear speech never grants permission. If there’s no decision before the timeout the request is denied.

Tapping **Deny** lets the model continue with a refusal. If Android pauses the chat or the assistant while the prompt is still unanswered, Nostos interrupts the turn. The same applies if you choose **Cancel action and type** or Android silences the recorder while it waits for a spoken decision. Nostos discards the pending approval without sending a decision to the model. Returning to the app cannot approve the old request.

Enabling YOLO for a profile approves **every enabled action** in that profile, including public page requests and external tools that can change data. This applies to chat, voice and the assistant shortcut. Tool grants, argument checks, network restrictions and Android permissions still apply. Turn it off in the same menu to restore the prompts.

## On-device MCP

Two built-in servers run inside the Android process. **Nostos Utilities** provides arithmetic and the device clock. **Nostos Web** reads and searches web material. The app uses [MCP initialization](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle), `tools/list` and `tools/call` over a [custom in-memory transport](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports). The phone opens no listening port and launches no external process. These tools work without an external MCP connection.

The calculator is enabled initially. Time and web tools start off. Results and receipts become part of the conversation. The model must support native function calls.

| Tool | Arguments | Behaviour |
| --- | --- | --- |
| `calculator` | `operation`, `a`, `b` | Local decimal arithmetic. |
| `local_time` | Empty object | Current date and time with the local UTC offset. No location or calendar permission. |
| `read_web_page` | `url`, optional `focus` | Fetch one approved public HTTPS page, extract readable text and up to five links, then rank passages locally using the focus words. |
| `lookup_wikipedia` | `title`, optional `focus` | Read the public English Wikipedia page for a title such as “Moon”. The prompt shows the exact address when YOLO is off. |
| `search_pages` | `query` | Search the 24 most recent distinct web excerpts in this chat, including earlier turns after a restart. Return up to five matches with source links. |

The search scope is the conversation’s saved page excerpts. Live reading needs a source address or article title. There is no hosted search API, background crawler or cross-chat index. The device sends the selected page address to the site. Focus words and saved-page search terms are processed locally. The model can see its own arguments and returned matches.

The reader handles HTML, Markdown and plain text up to 2,000,000 bytes. It extracts up to 4,800 characters and bounds the encoded result. Sites requiring scripts, cookies, logins or redirects may need a different public URL. Read each proposed address carefully. Untrusted page content can influence a model’s next request. With YOLO off, a previously approved host still needs approval on each call. See [network boundaries](privacy.md#public-page-reads).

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
3. Select **Approve selected tools**, then enable individual tools in **Chat controls**. The current chat’s restrictions apply when switching between text and voice.
4. With YOLO off, confirm or deny each external call after inspecting its destination and validated arguments. Descriptions and results come from the other server and can be misleading.

Nostos supports a bounded subset of MCP [Streamable HTTP](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports) and [tools](https://modelcontextprotocol.io/specification/2025-06-18/server/tools). It uses one connection per profile, negotiates compatible protocol versions, and reads up to 16 compatible tools from the first page. It accepts flat object schemas with up to 16 primitive properties, required fields, enum values, numeric bounds and string lengths. Results must contain text. There is no local stdio transport, server-initiated sampling, resource access, dynamic code loading or OAuth flow.

## Execution and recovery

The client assembles fragments by call or item index, waits for completion and retains provider call IDs. Chat uses tool-role messages. Responses and Realtime use `function_call_output`. A turn can have four tool rounds and eight calls. Approvals expire after 90 seconds and external calls time out after 20 seconds.

Before dispatching an external action, Nostos claims a fingerprint (in memory for temporary chats, durable for saved chats) for the turn, destination, tool and validated arguments, then checks the server’s current definition. A cancelled or uncertain action cannot be repeated automatically. Retrying the same turn in a branch carries the original turn identity. Changed arguments and new user turns are separate requests and prompt again when YOLO is off. A lost connection cannot prove what happened remotely. Inspect the service before requesting the action again.

The [registry](../app/src/main/java/dev/nostos/tools/ToolKit.kt) treats external results as untrusted tool data. A remote model may still be influenced by them, so review every proposed consequence.
