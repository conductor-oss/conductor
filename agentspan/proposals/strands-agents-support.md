# Proposal: Strands Agents support in the Python and TypeScript SDKs
[#1897](https://github.com/conductor-oss/conductor/issues/1897)

## Summary

This proposal builds a baseline from mechanisms the other integrations already use, and leaves the harder problems as
open questions.

- **Phase 1 (baseline):**
  - The client picks the mode automatically, as LangGraph and LangChain do.
  - A plain Strands agent (model, system prompt, function tools) is **translated** and orchestrated
    on the Conductor server, as OpenAI Agents and Google ADK are. This works in both languages.
  - Anything else falls back to **passthrough** in Python, using the existing passthrough
    machinery. In TypeScript it fails with the reasons, because the TypeScript SDK has no
    passthrough yet.
- **Phase 2:**
  - TypeScript passthrough
  - interrupts as `HUMAN` tasks (decided)
  - richer translation

## Decisions

| Question | Decision |
|---|---|
| Where does session state live? | Follow the rest of the agent SDK: Conductor stores no framework state |
| How is the Bedrock region set in translate mode? | By server configuration, since the server orchestrates the agent |
| Do Strands interrupts become `HUMAN` tasks? | Yes |

## How the existing integrations solve each problem

| Problem | What the existing integrations do | Strands baseline |
|---|---|---|
| Choosing the mode | LangGraph and LangChain choose on the client: extract when a model and tools are found, otherwise passthrough, with INFO-level logs (`frameworks/langgraph.py:67-151`, `frameworks/langchain.py:19-54`). OpenAI and ADK always translate | The same automatic choice, preferring translation. Two improvements: the chosen mode is written into the payload, so the server can't re-decide (as `LangChainNormalizer` does today), and a fallback logs a WARNING with its reasons |
| Payload shape | Generic serializers (Python `serialize_agent`, TypeScript `serializeFrameworkAgent`) with `_type` / `_worker_ref` markers. TypeScript keeps camelCase. `OpenAINormalizer` reads both spellings (`normalizer/OpenAINormalizer.java:101-102`); `GoogleADKNormalizer` reads snake_case only, so TypeScript ADK fields are dropped *(inferred)* | A Strands-specific serializer in each SDK emits one snake_case `strands/v1` shape. The normalizer reads only that shape |
| Model mapping | OpenAI and ADK normalizers add the prefix on the server (`openai/`, `google_gemini/`). LangGraph and LangChain infer it on the client from the class name. An unknown provider produces a bare name, which `ModelParser` rejects ("Expected 'provider/model'") | Mapping on the server, from the Strands provider class, in one table for both languages. An unknown provider means the agent can't be translated |
| Tools | `_register_framework_workers` (`runtime/runtime.py:3269`) feeds `ToolWorkerEntry.for_callable` (`runtime/_worker_entries.py:355`). It resolves an importable function, unwrapping `__wrapped__` chains, and probes it for spawn safety. The schema comes from the tool object. TypeScript registers extracted `func`s | The same path. The schema comes from `tool_spec.inputSchema` (unwrapping `json` in Python). The function is `_tool_func` / `__wrapped__` in Python; TypeScript calls `tool.invoke` |
| Credentials | Translated agents use the server's provider configuration. Tool workers receive `credentials=[...]` through `runtimeMetadata`, injected by `inject_via_env` | Reused. A passthrough bug must be fixed first (see [Found along the way](#found-along-the-way)) |
| Long runs | The SDK registers passthrough tasks with a 10 s response timeout and `lease_extend_enabled=True`. The lease manager then heartbeats for as long as the run lasts (`runtime/runtime.py:118-140`, `3334-3341`) | Reused unchanged |
| Sessions | Native agents take `session_id` on the run. The LangGraph passthrough passes it as `thread_id` (`frameworks/langgraph.py:1551-1553`). LangChain logs that it is ignored (`frameworks/langchain.py:99-103`) | Translate: native semantics. Passthrough: the worker passes `session_id` to the agent factory, so a Strands session manager can use it |
| Progress events | LangGraph and LangChain passthroughs POST `thinking`, `tool_call` and `tool_result` to `/agent/events/{executionId}`; LangGraph includes arguments and results. Claude also injects display-only tasks into the execution | LangGraph-style events from Strands hooks. Claude-style task injection is left for later |
| Human in the loop | Native `approvalRequired` and `human` tools compile to a `HumanTaskBuilder` pipeline. The client sees a `waiting` event (`service/AgentHumanTask.java:61`) and answers through `POST /api/agent/{executionId}/respond`. LangGraph supports this only through `@human_task` in graph-structure mode. **No integration handles framework-native interrupts** | Phase 2, because this is new ground. See [Interrupts](#interrupts-become-human-tasks) |
| Naming | The name comes from the framework object, otherwise `<framework>_agent`. There is no collision avoidance, and workflow version 1 is overwritten. Every unnamed LangGraph graph shares the name "LangGraph" *(inferred)* | When the name is Strands' default, derive `strands_<hash8>` and warn |
| Detection | Python maps type names and module prefixes. TypeScript duck-types in a fixed order (`frameworks/detect.ts`) | Python: add a `strands` module prefix. TypeScript: duck-type before the LangGraph check (see [Detection](#detection)) |
| Deploy and run by name | `agent_sdk` and the raw `agentDef` are stored, then re-normalized on each run (`service/AgentService.java:320-328`) | Works unchanged for `strands` |
| Tests | Python unit tests use `MagicMock`. Normalizer tests are JUnit with inline maps; `SkillNormalizerTest` loads JSON fixtures. `AgentSpanDeploymentContractEndToEndTest` drives framework payloads with scripted LLM turns. A server `mock` provider and recordings also exist (`RECORD_MOCKS.md`) | The same layers (see [Testing](#testing)) |
| Packaging | Extras with minimum-version pins, and lazy imports after detection | `strands = ["strands-agents>=1.68.0"]`. TypeScript: optional peer `@strands-agents/sdk` |

## Phase 1: the baseline

### Detection

- **Python:** add `"strands": "strands"` to `_FRAMEWORK_DETECTION` (`frameworks/serializer.py:27`).
  Today a Strands agent falls into the native-agent path.
- **TypeScript:** add the Strands check before the LangGraph check. A Strands `Graph` or `Swarm`
  has `invoke()` and a `nodes` Map (`multiagent/graph.js:87` in the Strands package), so it is
  detected as `langgraph` today. Strands has no runtime brand, and `instanceof` breaks across
  duplicate package copies, so the check duck-types on `invoke`, `stream`, `toolRegistry`,
  `appState`, `modelState`, `addHook` and `asTool`.

### Mode selection

Translation is possible when the agent meets all of these conditions; otherwise the client falls
back to passthrough:
- It is a single `Agent` with a string system prompt.
- Its model is in the server mapping table below.
- Its only parameters are `temperature` and `max_tokens`.
- Its tools are plain function tools: sync, with no `ToolContext` or `agent` parameter.
- It has none of: hooks, plugins, middleware, interventions, a custom conversation manager or
  session manager, MCP clients, structured output, a model router, live-agent vended tools, or a
  sandbox.

The client writes the mode into the payload. On fallback it logs a WARNING that lists the
reasons. In TypeScript, the fallback is an error with the same list until phase 2 adds
TypeScript passthrough.

### Payload

```json
{
  "schema": "strands/v1",
  "mode": "translate",
  "language": "python",
  "name": "research_assistant",
  "strands_version": "1.68.0",
  "agent": {
    "system_prompt": "You are a research assistant.",
    "model": {"provider": "BedrockModel", "model_id": "global.anthropic.claude-sonnet-4-6",
              "temperature": 0.2, "max_tokens": 4096},
    "tools": [{"name": "lookup", "description": "Look up a term.",
               "input_schema": {"type": "object", "properties": {"term": {"type": "string"}}},
               "_worker_ref": "lookup"}]
  },
  "fallback_reasons": []
}
```

A passthrough payload sets `mode: "passthrough"`, a `worker` task name, `agent: null`, and the
`fallback_reasons`.

`StrandsNormalizer` returns HTTP 400 for:
- an unknown `schema`
- a missing `mode`
- a passthrough without `worker`
- a translate payload with a provider it can't map

### Translate

The server compiles a native agent workflow from the payload. Model calls use the server's
provider configuration and credentials; for Bedrock, the region is `conductor.ai.bedrock.region`
(default `us-east-1`, `server/src/main/resources/application.properties:279`).

| Strands provider | Conductor model |
|---|---|
| `BedrockModel` | `bedrock/<model_id>` |
| `AnthropicModel` | `anthropic/<model_id>` |
| `OpenAIModel` (chat API) | `openai/<model_id>` |
| `GeminiModel` (Python), `GoogleModel` (TypeScript) | `google_gemini/<model_id>` |
| `LiteLLMModel`, `OllamaModel`, `MistralModel` (Python only) | `litellm/`, `ollama/`, `mistral/` |

Function tools become worker tools. `max_tokens` maps to `maxTokens`, and the per-call
`limits.turns` maps to `maxTurns`.

The following differences are accepted, as they are for OpenAI and ADK:
- Conductor's context handling replaces the 40-message sliding window.
- A 100-turn cap applies where Strands has none.
- Tool tasks are `optional: true` (`util/JavaScriptBuilder.java:676-680`), so a failed tool returns an
  error to the model, as it does in Strands.

### Passthrough (Python)

This reuses `_build_passthrough_func` and `PassthroughWorkerEntry` (`runtime/runtime.py:3442`) with
a new `strands` branch. Progress events, lease extension and credential injection all work the way
they do for LangGraph.

The worker needs a fresh agent for each task, for two reasons:
- Workers are spawned processes, so the agent has to be rebuilt inside the worker.
- A Strands agent allows only one invocation at a time.

The user therefore supplies a module-level factory:

```python
# Proposed API
def build_agent(session_id: str | None = None) -> Agent:
    ...

runtime.run(strands_agent(build_agent), "...", session_id="u-42")
```

A live agent passed in passthrough mode fails at registration. The error names the factory as the
fix, much as the spawn probe's `SpawnSafetyError` does for LangGraph today. The worker:
1. builds the agent inside `inject_via_env`, because `BedrockModel` creates its AWS client in its
   constructor
2. turns off console output
3. invokes the agent with the prompt
4. returns `result`, `stop_reason` and `usage`

A retry re-runs the whole agent unless the factory attaches a Strands session manager that uses
`session_id`. This matches the other passthrough frameworks.

## Phase 2

### TypeScript passthrough

Registering passthrough workers in the TypeScript `AgentRuntime` (`runtime.ts:1526-1548`) is a
prerequisite. It also fixes the stall in TypeScript LangGraph and LangChain passthrough. After that,
the Strands TypeScript worker mirrors the Python one. In TypeScript a factory is optional, because
workers run in-process: a live instance limits the worker to one task at a time.

### Interrupts become HUMAN tasks

The passthrough workflow becomes a loop:
1. `_fw_task` runs the agent.
2. A `SWITCH` checks `stop_reason`.
3. On `interrupt`, a `HumanTaskBuilder` pipeline shows the pending interrupts, the same way
   LangGraph human nodes are built (`compiler/AgentCompiler.java:3078`).
4. The human answers through the existing respond API.
5. The next `_fw_task` receives the agent's `session`-preset snapshot from the previous iteration,
   plus the answers. It calls `load_snapshot` / `loadSnapshot` and resumes with `interruptResponse`
   blocks.

The snapshot travels inside the execution, as native agents keep `_agent_state` in workflow
variables (`compiler/MultiAgentCompiler.java:432`), so resuming needs no session manager.

On resume, Strands re-runs each interrupted tool from the start. Code that ran before
`interrupt()` therefore runs twice.

### Richer translation

These are candidates, each to be added only with a fidelity test:
- `Swarm` to `Strategy.SWARM`
- agents used as tools to agent tools
- structured output, once the server enforces the schema
- MCP clients

## Found along the way

These affect existing integrations too. They are listed here because Strands depends on the first
two:

1. **Passthrough credentials are never delivered.** `_register_passthrough_worker` reads
   `credential_names` from the worker function (`runtime/runtime.py:3333`), but `PassthroughWorkerEntry`
   keeps them in `kwargs`, so `runtimeMetadata` is never stamped. The run then uses whatever is in
   the ambient environment.
2. **Async tools are not awaited.** `run_tool_task` calls the tool function directly
   (`runtime/_dispatch.py:376`). An `async` tool therefore returns a coroutine instead of a result
   *(inferred)*. Strands tools are often async.
3. **TypeScript ADK payloads are camelCase,** but `GoogleADKNormalizer` reads snake_case only, so
   fields like `subAgents` are dropped *(inferred)*.
4. **TypeScript LangGraph and LangChain serializers emit `google/...`.** The server has no provider
   with that id; Gemini is registered as `google_gemini` *(inferred)*.
5. **LangChain agents with tools stall.** `LangChainNormalizer` always builds a passthrough task, so
   an extracted model-and-tools payload compiles to a task that no worker polls, in both
   languages *(inferred)*.

## Testing

Testing follows the existing layers:
- **SDK unit tests:** `tests/unit/ai/test_strands_*.py` and `src/agents/__tests__/frameworks/strands.test.ts`.
  They build real Strands agents around a stub `Model` subclass instead of `MagicMock`. Strands'
  `Model` base class is public, so this is cheap.
- **Normalizer:** `StrandsNormalizerTest` with JSON fixtures under
  `agentspan/src/test/resources/strands/`, as `SkillNormalizerTest` does. The SDK tests check their
  payloads against copies of the same fixtures.
- **End to end:** add `strands` cases to `AgentSpanDeploymentContractEndToEndTest`, with scripted LLM
  turns, covering deploy, run by name, and one translated tool call.

## Phases

| Phase | Scope | Done when |
|---|---|---|
| 0 | Fix the passthrough credential stamping, and decide how to handle async tools | Existing passthrough frameworks receive stored credentials |
| 1 | Detection, `StrandsNormalizer`, translate in both languages, Python passthrough with a factory | Unit, normalizer and end-to-end tests pass |
| 2 | TypeScript passthrough, interrupts as `HUMAN` tasks, richer translation | Each item ships with its own tests |

## Open questions

These are left open on purpose. Each can be settled once the baseline runs.

1. **Translation fidelity.** Is it acceptable to replace the sliding window, impose the turn cap and
   use Conductor's tool retries, as the OpenAI and ADK integrations already do? Or should those
   differences block translation?
2. **Async tools.** Fix `run_tool_task` to await coroutines, which helps every framework, or keep
   async Strands tools out of translation for now?
3. **Passthrough without a factory.** Should the client rebuild agents from an extracted recipe
   (provider class, config, tool import paths), as the Claude integration rebuilds its options from
   plain config, so that users can pass a live agent?
4. **Naming.** Derive names for Strands' defaults, require explicit names, or fix naming for every
   framework at once? LangGraph has the same collision today.
5. **Interrupts.**
   - When several interrupts happen at once, does one `HUMAN` task collect all the answers, or does
     each interrupt get its own task?
   - How large can a snapshot get before it needs external payload storage?
6. **Progress events.** Are LangGraph-style events enough, or should Strands also inject display
   tasks into the execution, as Claude does?
7. **Contract fixtures.** Copy the fixtures into each repo, publish them, or generate them from one
   source?
8. **Scope.** Should items 3-5 in [Found along the way](#found-along-the-way) be fixed as part of
   this work or tracked as separate issues?
