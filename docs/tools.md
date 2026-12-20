# Agent tools

A server may run tools within its own infrastructure. Nostos displays catalog entries and supported server events as reported. Those actions remain under server control. The client registry advertises only the allowed local functions and approved external tools for the current conversation. It exposes no shell, general HTTP client, settings editor, file path access or mechanism to install more tools.

## On-screen panels

The built-in `show_panel` function gives an agent a way to keep speech brief while showing details. It works in text chat, Turn-based Voice, Realtime and the Android assistant. The endpoint must support native tool calls. In **Settings → Tools & permissions**, choose the default for new chats. Change an existing text chat in **Chat controls**. Options are **Off**, **Ask each time** or **Always allow**. The default allows the local display tool.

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

The response includes `displayed: true` and `selection: "local_only"`. Choices update the on-device detail card. There is no follow-up network request, remote image fetch, link activation, HTML rendering or callback. In the overlay use **+ → Collapse details** to hide a panel and **Show details** to reopen it. Selection and scroll position survive that toggle.

## Calculator

`calculator` takes numeric `a` and `b` and one of `add`, `subtract`, `multiply` or `divide` in `operation`. The default is **Ask each time**. Invalid arguments are blocked and division by zero returns a tool error. The function uses local decimal arithmetic on validated finite inputs. No expression language is evaluated.

## External tools

1. Open **Settings → Tools & permissions** and add an MCP server. Use the full service URL including its path. Enter a bearer credential if required.
2. Choose **Connect & review tools**. This contacts the server for initialization and discovery. Review the descriptions and schemas and approve only tools you intend to use.
3. Enable approved tools individually in a text conversation’s controls. Turn-based voice uses the same chat. A fresh Realtime session advertises the local tools configured for new conversations.
4. Confirm or deny each external call after inspecting its destination and validated arguments. Descriptions and results come from the other server and can be misleading.

Nostos supports a bounded subset of MCP [Streamable HTTP](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports) and [tools](https://modelcontextprotocol.io/specification/2025-06-18/server/tools). It uses one configured connection, negotiates compatible protocol versions, and reads up to 16 compatible tools from the first page. It accepts flat object schemas with up to 16 primitive properties, required fields, enum values, numeric bounds and string lengths. Results must contain text. There is no local stdio transport, server-initiated sampling, resource access, dynamic code loading or OAuth flow.

## Execution and recovery

The client assembles fragments by call or item index, waits for completion and retains provider call IDs. Chat uses tool-role messages. Responses and Realtime use `function_call_output`. A turn can have four tool rounds and eight calls. Approvals expire after 90 seconds and external calls time out after 20 seconds.

Before dispatching an external action, Nostos claims a durable fingerprint for the turn, destination, tool and validated arguments, then checks the server’s current definition. A cancelled or uncertain action cannot be repeated automatically. Retrying the same turn in a branch carries the original turn identity. Changed arguments and new user turns are separate requests and still require approval. A lost connection cannot prove what happened remotely. Inspect the service before requesting the action again.

The [registry](../app/src/main/java/dev/nostos/tools/ToolKit.kt) treats external results as untrusted tool data. A remote model may still be influenced by them, so review every proposed consequence.
