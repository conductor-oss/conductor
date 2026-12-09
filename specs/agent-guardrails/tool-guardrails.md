# Tool guardrails: behavior contract

Status: proposal, 2026-12-09. Ticket: CCOR-13801. Code references are to `main` at `27989da47` unless a line names another repository.

This note defines what a guardrail attached to a tool must guarantee in a Conductor agent. It replaces the approach of #1977. The PRs in [Work split](#work-split) implement it one step at a time.

## Summary

- A tool guardrail checks one tool. It never checks, blocks or changes the calls or results of another tool.
- Position `input` and position `output` (the default) check the tool call before the tool runs. `main` does this today, and it does not change.
- A new position, `result`, checks the tool result after the tool runs. The name is a working name (open question 1).
- The guardrails of one tool run in their configured order. Each guardrail checks the content as the guardrails before it left it.
- When the server cannot apply a verdict correctly, it blocks the call or the result. Content that a guardrail rejected never reaches a tool, and the server does not send it to the model.
- Tool guardrails never change the agent's final answer.
- The model learns what happened to each of its tool calls.

## Terms

| Term | Meaning |
|---|---|
| tool call | One entry of the `toolCalls` output of the agent's `LLM_CHAT_COMPLETE` task. |
| turn | One iteration of the agent's `DO_WHILE` loop. |
| call check | A guardrail evaluation of a tool call, before the tool runs. |
| result check | A guardrail evaluation of a tool result, after the tool runs. |
| verdict | The outcome of one evaluation: pass, `retry`, `fix`, `human` (approve, edit or reject), or `raise`. |
| block | The server does not run the call (call check), or it replaces the result with a blocked message (result check). |

## Behavior on `main`

These facts come from the code. Each one is a reason for an invariant below.

| # | Fact | Where |
|---|---|---|
| M1 | All tool guardrails run in one gate, before the approval step and before the fork, in every tool-call turn. | `ToolCompiler.java:1960`, called at `:1533` and `:1931` |
| M2 | The gate merges the guardrails of all tools into one list. Each guardrail checks every call of the turn, also the calls to other tools. | `ToolCompiler.collectToolGuardrails`, `ToolCompiler.java:1945` |
| M3 | The gate ignores `position`, so an `output` tool guardrail checks the call, not the result. Agent-level guardrails are filtered to `output`; the server drops every other agent-level position. | gate: as M1; filter: `GuardrailCompiler.java:83`, `AgentCompiler.java:1943` |
| M4 | The content is text: `Tool: <name>`, `Arguments: <json>`, `---` for each call. | `JavaScriptBuilder.formatToolCallsScript`, `JavaScriptBuilder.java:434` |
| M5 | `retry` sends feedback to the next LLM call as a `user` message, but the tool still runs with the rejected arguments. | `AgentCompiler.java:644-650` |
| M6 | `fix` writes the fixed text to `_fixed_output`, which becomes the agent's final answer. The tool runs with the original arguments. | `GuardrailCompiler.java:484`, `AgentCompiler.java:1890` |
| M7 | A human edit writes `_human_edited_output`, which also becomes the final answer. The tool runs with the original arguments. | `GuardrailCompiler.java:564`, `AgentCompiler.java:1891` |
| M8 | The tool guardrail outputs are in the loop condition. In a later turn without tool calls, the condition reads a `retry` from an earlier turn, and the loop runs to `maxTurns`. | `AgentCompiler.java:641`, `:1034` |
| M9 | Inside the loop, `${ref.output}` of a task that did not run in this turn resolves to its output from an earlier turn. Each task also exposes `${ref.iteration}`. | `ParametersUtils.java:153-159` |
| M10 | The retry budget compares the loop iteration with `maxRetries`. The iteration starts at 1. With the default of 3, a guardrail that fails from turn 1 retries twice, and a guardrail that first fails in turn 3 or later raises with no retry. This also applies to agent-level guardrails. | `JavaScriptBuilder.java:383`, `:420`, `:484`; `DoWhile.java:109` |
| M11 | Regex and LLM guardrails change `fix` to `raise`. Only custom guardrails can fix. A custom `fix` without `fixed_output` becomes `raise`. | `JavaScriptBuilder.java:384`, `:421`, `:485` |
| M12 | The swarm compiler compiles the gate but drops its retry refs. Retry feedback from a tool guardrail does not reach the model there. | `MultiAgentCompiler.java:1668` |
| M13 | Plan-and-compile checks each planned call against the guardrails of its tool only, on the arguments as JSON. It ignores `position`, and every verdict except pass ends the run. | `PlanAndCompileTask.java:1048` |
| M14 | `position` defaults to `output` in the server and in the Python and JavaScript SDKs. | `GuardrailConfig.java:37`; python-sdk `guardrail.py:136`; javascript-sdk `src/agents/guardrail.ts:36` |
| M15 | The Python and Go SDKs also check tool guardrails in the tool worker: `input` before the tool function, on the arguments as JSON; `output` after it, on the result. An audit on 2026-12-04 found no such check in the JavaScript, Java, C#, Ruby and Rust SDKs. | python-sdk `runtime/_dispatch.py:355-405` at `908f991c`; go-sdk `sdk/ai/tool_guardrails.go:87-145` at `553eeb9` |
| M16 | The user guide says that a tool output guardrail validates "data returned by a tool". The server never did this. | `docs/devguide/ai/agent-guardrails.md:35` |

## Decisions

| # | Decision | Choice | Reason |
|---|---|---|---|
| D1 | Meaning of `input` and `output` on a tool guardrail | Both check the call before the tool runs, as on `main`. | `output` is the default (M14). Existing agents block calls without a position: python-sdk `examples/agents/62_cli_tool_guardrails.py` blocks `rm -rf` this way. #1977 moved `output` checks after the tool, and `toolLevelLlmGuardrailGatesWorkerExecutionAndFailsClosedOnRejection` failed. |
| D2 | How to check a tool result | A new, explicit position: `result`. | Only an explicit opt-in may move a check after the side effect. |
| D3 | Scope | Per tool (T1). | The SDKs attach guardrails to one tool. The user guide says to put a tool guardrail "closest to the side effect it protects". |
| D4 | Several guardrails on one tool | A pipeline (T3). | Fixes made independently from the same original text undo each other. #1977 showed this. |
| D5 | Unit of evaluation | One evaluation for all calls to one tool in one turn. | One evaluation for each call needs a sub-workflow for each call, because a dynamic fork branch is one task. |
| D6 | A verdict the server cannot apply correctly | Block. | A guardrail must never let content it rejected through. |

## Invariants

Each invariant has a real-engine test (see [Tests](#tests)).

**T1 Scope.** The guardrails of a tool are evaluated only in turns in which the model calls that tool. They see only the calls (call check) or the results (result check) of that tool. A verdict on one tool never blocks, runs or changes the calls or results of another tool. `raise` and human reject are the exceptions: they end the run.

**T2 Position.** `input` and `output` are call checks. `result` is a result check: it runs before any later task or LLM call uses the result. `result` on an agent-level guardrail is a deploy error.

**T3 Order.** The guardrails of one tool at one position run in their configured order. Each guardrail checks the content as the guardrails before it left it: the original, or the latest fix. Earlier guardrails do not check a later fix again (open question 3).

**T4 Verdicts.** The [verdict table](#verdict-table) defines each verdict.

**T5 Retry budget.** `maxRetries` counts the failures of that guardrail in the run, not the loop turns. After `maxRetries` retries, the next failure raises.

**T6 What the model is told.** In the next LLM call:

- each tool call in the history has exactly one tool result;
- a blocked call shows as blocked, with the message of the guardrail;
- a fixed call shows the arguments that ran, and its result says that a guardrail changed them;
- the tool-call history does not send content again that a guardrail rejected or removed.

**T7 Final answer.** Tool guardrails never write `_fixed_output` or `_human_edited_output`. Only agent-level guardrails change the final answer of the agent.

**T8 No stale verdicts.** No task acts on a guardrail output from an earlier turn (M9). The guardrails of a tool run only in a turn that calls the tool, so the resolve step reads the verdicts of a tool only when the turn calls that tool (#1990).

**T9 Every compile path.** The LLM loop, the swarm compiler and plan-and-compile apply T1-T8. A path that cannot apply a rule fails closed and says so:

- Plan-and-compile has no loop to retry in. It can keep ending the run on every verdict except pass (M13). It must reject `result` at deploy until it supports result checks.
- The swarm compiler must send tool guardrail retry feedback to the model, as the other loops do (M12).

## Verdict table

Only custom guardrails can return `fix` (M11).

| Verdict | Call check (`input`, `output`) | Result check (`result`) |
|---|---|---|
| pass | The call runs, unless another guardrail of that tool blocks it. | The result stays. |
| `fix` | The calls run with the fixed arguments. The server blocks the calls when the tool has more than one call in the turn, or when the fixed text does not give exactly one `Arguments:` object. | The fixed content replaces the result. The server blocks the results when the tool has more than one call in the turn. |
| `retry` | The calls of that tool do not run. The model gets the message of the guardrail and can call again. After the budget (T5), `raise`. | A blocked message replaces the result. The tool does not run again by itself. |
| `human` approve | As pass. | As pass. |
| `human` edit | As `fix`, with the edited text. | As `fix`, with the edited text. |
| `human` reject | The run ends as `FAILED`. | The run ends as `FAILED`. |
| `raise` | The run ends before any tool of the turn runs. | The run ends. The tool already ran, so its side effects stay. |

The approval step of a tool with `approval_required` comes after the call checks. The approver sees the calls that will run.

## What the model sees

T6 needs a tool result for each call, also for a blocked call. There are two candidates. C1 (#1989) uses (b): it needs no change to the history mapper. D changes the mapper anyway (T6 for fixed calls) and can move to (a).

- **(a) Blocked result in the fork.** The resolve step replaces each blocked call with an `INLINE` task in the fork. The task returns the blocked message. The history mapper then finds a result for every call. The mapper must also show the arguments that ran, not the arguments the model sent: today it takes them from the LLM output.
- **(b) User message (#1977).** The server drops the blocked calls from the history and adds the guardrail message as a `user` message. This meets T6, but the text is in the voice of the user. A model can read it as a new request, as it did with "Please continue where you left off.".

## Compiled shape

This is a candidate for the PRs, not a requirement.

```
LLM_CHAT_COMPLETE
SWITCH tool_call
  for each tool X with call checks:
    SWITCH "X is called in this turn"
      yes: format the calls of X -> G1 -> carry -> G2 -> carry ... -> verdict X
  resolve: read the verdicts of X only when this turn calls X (T8);
           build the effective calls: run, fixed or blocked
  approval step (tools with approval_required), on the effective calls
  enrich -> FORK_JOIN_DYNAMIC -> JOIN
  for each tool X with result checks:
    SWITCH "X ran in this turn"
      yes: format the results of X -> R1 -> carry -> ... -> verdict X
  apply: replace the fixed or blocked results of that tool only
  state merge: _last_tool_results reads the applied results
```

A `carry` task is an `INLINE` task. It outputs the fixed content when the guardrail before it fixed, else the content that guardrail checked.

Rules for the implementation:

- Build the execution chain with an explicit reference to the effective calls. Do not rewrite references after the chain is built (#1977 `replaceInputRef`).
- Do not depend on the order of the tasks in the cases of another compiler's `SWITCH` (#1977 `computeIfPresent("fix", ...)`).
- Pass verdict data between tasks as JSON objects. Parse text only for the `Arguments:` lines of a custom `fix`, which is the existing custom guardrail contract.

## Compatibility

| Case | Effect |
|---|---|
| Any SDK sends `input` or `output` to a new server | The same as `main`, plus the defect fixes. |
| A new SDK sends `result` to a new server | A result check. The SDK must not also check `result` in the tool worker. |
| A new SDK sends `result` to an old server | The old server ignores `position` on tool guardrails (M3). The guardrail checks the call text, and nothing checks the result. SDKs must state the minimum server version for `result`. |
| `result` on an agent-level guardrail | New server: deploy error. Old server: the server drops the guardrail without an error (M3). |

Follow-up work in each SDK: accept `result` on tool guardrails only, send it, skip it in the client-side checks (M15), and document it.

## Failure handling

- A guardrail task that fails (error or timeout) must fail the run or block. It must never let the call or result through. C1 adds a test.
- Delivery is at least once, so a guardrail worker can run twice on the same content. A guardrail must give the same verdict for the same content and have no side effects.
- `raise` on a result check ends the run after the tool ran. A result check cannot undo a side effect. Use a call check to prevent one, and make tools idempotent.

## Work split

| PR | Scope | Base |
|---|---|---|
| #1987 | API key not logged when a provider fails to start. Not a guardrail change. | `main` |
| this PR | This note. | `main` |
| C1, #1989 | Call-side T4 (blocked calls do not run; fixes apply or block), T6 for blocked calls, T7, T8, the loop condition (M8), swarm retry feedback (M12). The `after_tool` callback runs only when the tools ran. | `main` |
| S, #1990 | T1 per-tool scope. | C1 |
| C2, #1991 | T2 `result`: result-side T4; deploy errors for `result` on agent level and in plan-and-compile; correct the user guide (M16). | S |
| D, #1992 | T3 pipeline, T6 for fixed calls, human edit as `fix`. | C2 |
| F, #1993 | T5 retry budget, for tool and agent-level guardrails. | `main` |
| B | No "Please continue where you left off." after a tool result; re-recorded playback recordings. Not a guardrail change. | `main` |
| E | A retried LLM task keeps its conversation and JSON instruction. Earlier attempts: #1480, #1523. Not a guardrail change. | `main` |

PR #1978 holds the tests below until the PR that fixes each defect takes them over.

## Tests

The tests run the real engine in `AgentSpanDeploymentContractEndToEndTest`: `./gradlew :conductor-test-harness:agentspanDeterministicE2E`. They script the LLM and run custom guardrails as workers, so they need no provider key.

| Test | Checks | Green after |
|---|---|---|
| A tool guardrail with the default position runs before the tool. | D1 | `main` (a pin) |
| A blocked call never reaches the worker. | T4 | C1 |
| One fix on one call: the worker gets the fixed arguments. | T4 | C1 |
| A tool guardrail fix does not replace the final answer of an agent that also has an output guardrail. | T7 | C1 |
| Two fixes on one call: the worker never gets content that a guardrail rejected. | D6 | C1 (by blocking) |
| Two fixes on one call: the worker gets both fixes. | T3 | D |
| The guardrail of tool A is not evaluated for a call to tool B, alone or in the same turn. | T1 | S |
| A blocked call to one tool does not stop a call to another tool in the same turn. | T1 | S |
| A `result` guardrail sees the result, and only the result of that tool changes. | T2 | C2 |
| A result fix, then a failing result guardrail: the rejected content never reaches the next LLM call. | T3, D6 | C2 (by blocking), D |
| Human approve, edit and reject on a tool guardrail, call and result side. Not written yet: unit tests cover the logic. | T4, T7 | C1 (approve, reject, no final-answer change), C2 (result approve), D (edit) |
| A verdict from an earlier turn does not act in a later turn. | T8 | C1 |
| The retry budget counts failures, not turns, for a tool guardrail and for an agent-level guardrail. | T5 | F |
| The next LLM call shows what ran. | T6 | C1 (blocked), D (fixed) |

## Alternatives considered

- **Read `output` as a result check** (#1977). Rejected: it moves existing checks after the side effect without notice (D1).
- **Check `output` twice**, on the call before the tool and on the result after it. Rejected: it doubles the cost of LLM judges, and a guardrail written for results also fires on arguments.
- **Make `input` the SDK default for tool guardrails.** Rejected as the only fix: seven SDKs change, and old clients still send `output`.
- **One evaluation for each call, with a sub-workflow for each guarded call.** Deferred: it is heavier and nests the UI. One evaluation per tool with blocking covers the common case of one call per tool per turn.
- **A structured fix contract**, where a custom guardrail returns arguments for each call id. Deferred: it changes the custom guardrail contract in every SDK.

## Open questions

1. The name of the new position: `result`, `tool_output` or `after`.
2. The server drops agent-level `input` guardrails (M3). Where do they run, if anywhere?
3. Should all guardrails check the final content again after a fix? This costs one more evaluation of each guardrail.
4. Should the Python and Go SDKs keep their client-side `output` check (M15)? It checks different content from the server.
