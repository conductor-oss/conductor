---
description: "AI system-task reference for Conductor LLM, vector, media, MCP, and A2A tasks."
---

# AI Tasks

AI task types are registered by the `ai` module. Enable them with `conductor.integrations.ai.enabled=true`, then configure the relevant provider, vector database, MCP server, or A2A endpoint. These types are mapped to server-managed tasks; they are not ordinary user-defined `SIMPLE` task definitions.

## LLM

| Type | Purpose |
|---|---|
| `LLM_CHAT_COMPLETE` | Chat completion, including model tool-calling support. |
| `LLM_TEXT_COMPLETE` | Single-prompt text completion. |

Both require a configured LLM provider and model in task input.

## Embeddings and vector databases

| Type | Purpose |
|---|---|
| `LLM_GENERATE_EMBEDDINGS` | Generate embeddings for supplied text. |
| `LLM_INDEX_TEXT` | Generate embeddings and index text. |
| `LLM_STORE_EMBEDDINGS` | Store precomputed embeddings. |
| `LLM_SEARCH_INDEX` | Embed a query and search an index. |
| `LLM_SEARCH_EMBEDDINGS` | Search an index with supplied embeddings. |
| `LLM_GET_EMBEDDINGS` | Retrieve stored embeddings. |

Vector operations require a configured vector database and, where the operation generates vectors, an embedding provider/model.

## Media and documents

| Type | Purpose |
|---|---|
| `GENERATE_IMAGE` | Generate images from a prompt. |
| `GENERATE_AUDIO` | Generate audio from text. |
| `GENERATE_VIDEO` | Generate video from supported prompt or image inputs. |
| `GENERATE_PDF` | Generate a PDF document. |
| `CONVERT_DOCUMENT` | Convert markdown to a document format: `pdf` or `html`. |

Provider-backed media tasks require the corresponding provider configuration. PDF generation and document conversion use the AI module's registered task implementation and call no LLM.

When file storage is enabled, these tasks store the files they generate in file storage and return a `conductor://file/` handle. See [File storage](../../../advanced/file-storage.md#files-generated-by-ai-tasks).

### CONVERT_DOCUMENT

Converts markdown to one document. Every format reads the same markdown as `GENERATE_PDF`: GitHub Flavored Markdown with tables, strikethrough, task lists, footnotes, autolinks and definition lists.

| Input | Description |
|---|---|
| `markdown` | Required. The markdown text. |
| `format` | Required. `pdf` or `html`. |
| `outputLocation` | Optional. Where to store the document. Without it, the task uses file storage when it is enabled, else `conductor.file-storage.parentDir`. |
| `pageSize`, `marginTop`, `marginRight`, `marginBottom`, `marginLeft`, `theme`, `baseFontSize` | Optional. PDF page options, with the same defaults as `GENERATE_PDF`. Other formats ignore them. |

The output `result` holds `location`, `format`, `contentType` and `sizeBytes`. `media` holds the same location and content type.

The `html` format gives a complete page with its own styles. Images given as `conductor://file/` handles are embedded as `data:` URIs, `http(s)` images stay links, and raw HTML in the markdown is escaped.

A missing `markdown` or an unsupported `format` fails the task without retry.

```json
{
  "name": "convert",
  "taskReferenceName": "convert",
  "type": "CONVERT_DOCUMENT",
  "inputParameters": {
    "markdown": "# Report\n\n| Provider | GPUs |\n|---|---|\n| A | 10 |",
    "format": "html"
  }
}
```

## MCP

| Type | Purpose |
|---|---|
| `LIST_MCP_TOOLS` | Discover tools exposed by an MCP server. |
| `CALL_MCP_TOOL` | Invoke a named MCP tool. |

Supply the MCP server connection details in task input. The server must be reachable from Conductor.

`CALL_MCP_TOOL` also accepts an optional `mcpOptions` object. Without it, the call uses the default request: Conductor, as the MCP client, first sends `initialize` to the MCP server, then sends the tool call, and sends the tool call without `initialize` when the server does not support it. `"mcpOptions": {"protocolVersion": "2026-07-28"}` selects MCP protocol revision `2026-07-28`, with the MCP Tasks extension: the server decides per call whether to answer immediately or to run the tool as a task. See [Selecting the MCP protocol version: `mcpOptions`](../../../../devguide/ai/mcp-guide.md#selecting-the-mcp-protocol-version-mcpoptions).

## Decision

| Type | Purpose |
|---|---|
| `SWITCH` with `evaluatorType: decision` | Ask one `choice` question and run the matching branch. |

Requires `conductor.ai.decision.api-key`.

## A2A agents

| Type | Purpose |
|---|---|
| `GET_AGENT_CARD` | Fetch an A2A agent card from `agentUrl`. |
| `AGENT` | Send work to a Conductor or remote A2A agent and await its result. |
| `CANCEL_AGENT` | Cancel a running Conductor or remote A2A agent task. |

These task workers are registered by the AI integration. Remote A2A calls require `agentUrl`; `CANCEL_AGENT` uses an execution ID for a Conductor target or an agent URL and task ID for a remote target. See the [A2A integration guide](../../../../devguide/ai/a2a-integration.md) for protocol details.
