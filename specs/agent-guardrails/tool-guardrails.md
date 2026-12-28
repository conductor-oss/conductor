# Tool guardrails: behavior contract

Status: the behavior contract that #2049 implements. Proposed 2026-12-09; decisions D7-D11 added 2026-12-10; D1, D2 and D7 revised and D12 added 2026-12-11. Updated 2026-12-15: merged with `main` (#1930, #1981, #1995) and the E2 fix (#2054); M22, M23 and D13 added. Updated 2026-12-16: checked against the code of #2049; M24-M26 (fixed in #2049) and two gaps that #2049 does not close (see [Known issues](#known-issues-outside-this-split)) added. Updated 2026-12-17: the review of #2049 of 2026-12-16 (LingSen, issue comments with reproductions; "review item N" below is the numbering of that review): M27-M34, D14 and D15 added, D10 extended to LLM judges and tripwire outputs, T5, T6, T7, T9 and the known issues updated. Updated 2026-12-23: the storage change of CCOR-13900 ([Compiled shape](#compiled-shape), [Storage](#storage-ccor-13900), [Storage tests](#storage-tests-ccor-13900)); the six input names and agent `requiredTools` in the known issues. Updated 2026-12-28: the review of the CCOR-13900 branch: what the block records in place of the data, the fail-closed rules and the event stream ([Storage](#storage-ccor-13900)). Ticket: CCOR-13801; follow-up tickets CCOR-13878 to CCOR-13887, named next to each open issue below. Code references in [Behavior on `main` before #2049](#behavior-on-main-before-2049) are to `main` at `27989da47` unless a line names another repository. `main` has moved since (for example #1881 and #2017), so line numbers can differ on a newer `main`.

This note defines what a guardrail attached to a tool must guarantee in a Conductor agent. It replaces the approach of #1977. #2049 implements it: it combines the PRs in [Work split](#work-split).

## Summary

- A tool guardrail checks one tool. It never checks, blocks or changes the calls or results of another tool.
- Position `input` checks the tool call before the tool runs. A tool guardrail without a position does the same, so it never runs after a side effect.
- Position `output` checks the tool result after the tool runs. On `main`, `output` checked the call (M3): this changes.
- The guardrails of one tool run in their configured order. Each guardrail checks the content as the guardrails before it left it.
- When the server cannot apply a verdict correctly, it blocks the call or the result. Content that a guardrail rejected never reaches a tool, and the server does not send it to the model.
- Tool guardrails never change the agent's final answer.
- The model learns what happened to each of its tool calls. A blocked call gets a tool result that says so.
- A rejected answer never becomes the agent's result: when the loop ends on a turn where an output guardrail asked for a retry, the run fails (D13, D14).
- Gaps remain in #2049: a team's output guardrail does not raise on the last allowed turn (D13), the server does not check the output of an external guardrail, and the review of 2026-12-16 found more gaps in multi-agent paths and in the released Java and C# SDKs. See [Known issues](#known-issues-outside-this-split).

## Terms

| Term | Meaning |
|---|---|
| tool call | One entry of the `toolCalls` output of the agent's `LLM_CHAT_COMPLETE` task. |
| turn | One iteration of the agent's `DO_WHILE` loop. |
| call check | A guardrail evaluation of a tool call, before the tool runs. |
| result check | A guardrail evaluation of a tool result, after the tool runs. |
| verdict | The outcome of one evaluation: pass, `retry`, `fix`, `human` (approve, edit or reject), or `raise`. |
| block | The server does not run the call (call check), or it replaces the result with a blocked message (result check). |

## Behavior on `main` before #2049

These facts come from the code. Each one is a reason for an invariant below. #2049 changes most of them.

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
| M11 | Regex and LLM guardrails change `fix` to `raise`. Custom guardrails can fix; a custom `fix` without `fixed_output` becomes `raise`. External guardrails can also fix, because the server uses their output as it is (see [Known issues](#known-issues-outside-this-split)). | `JavaScriptBuilder.java:384`, `:421`, `:485` |
| M12 | The swarm compiler compiles the gate but drops its retry refs. Retry feedback from a tool guardrail does not reach the model there. | `MultiAgentCompiler.java:1668` |
| M13 | Plan-and-compile checks each planned call against the guardrails of its tool only, on the arguments as JSON. It ignores `position`, and every verdict except pass ends the run. | `PlanAndCompileTask.java:1048` |
| M14 | `position` defaults to `output` in the server and in all seven SDKs: Python, JavaScript, Go, Java, C#, Ruby and Rust (checked on `main` of each SDK on 2026-12-16). | `GuardrailConfig.java:37`; python-sdk `src/conductor/ai/agents/guardrail.py:136`; javascript-sdk `src/agents/guardrail.ts:36`; go-sdk `sdk/ai/guardrail.go:60`; java-sdk `conductor-client-ai/src/main/java/org/conductoross/conductor/ai/guardrail/Guardrail.java:66`; csharp-sdk `Conductor.AI/Guardrail.cs:24`; ruby-sdk `lib/conductor/agents/guardrail.rb:35`; rust-sdk `src/agents/guardrail.rs:191` |
| M15 | The Python and Go SDKs also check tool guardrails in the tool worker: `input` before the tool function, on the arguments as JSON; `output` after it, on the result. An audit on 2026-12-04 found no such check in the JavaScript, Java, C#, Ruby and Rust SDKs. | python-sdk `runtime/_dispatch.py:355-405` at `908f991c`; go-sdk `sdk/ai/tool_guardrails.go:87-145` at `553eeb9` |
| M16 | The user guide says that a tool output guardrail validates "data returned by a tool". The server never did this. | `docs/devguide/ai/agent-guardrails.md:35` |
| M17 | The normalize script of custom guardrails counts a worker output as a pass when the output is empty, is not an object, or has none of the fields it knows (`passed`, `on_fail`, `fixed_output`, the tripwire fields). A guardrail task that fails ends the run. | `JavaScriptBuilder.java:467`, `:492` |
| M18 | All agent-level output guardrails check the LLM text, not the text after the fixes before them. Each `fix` overwrites `_fixed_output`, so the last fix becomes the final answer, and no guardrail checks it. | `AgentCompiler.java:323`, `:614`, `:1006`; `GuardrailCompiler.java:484` |
| M19 | The Python SDK checks agent-level `input` guardrails (M3) on the client: on the prompt of each run that it starts, for the top agent only. The Go SDK does not check them. The normalizer of OpenAI Agents SDK agents maps `input_guardrails` to `input`, so the server drops those too. The user guide promises agent input guardrails. | python-sdk `runtime/runtime.py:2600` at `908f991c`; go-sdk `sdk/ai/guardrail.go:24` at `553eeb9`; `OpenAINormalizerTest.java:62`; `docs/devguide/ai/agent-guardrails.md:32` |
| M20 | The history mapper adds a tool call to the history only when a tool task ran for it, so a blocked call leaves the history. OpenAI response chaining (`previous_response_id`) is in the code but not called. With chaining, the provider keeps each call and requires a result for it. | `AgentChatCompleteTaskMapper.java:469`; `AIModelTaskMapper.java:138` |
| M21 | For a provider without assistant prefill (Anthropic), the history mapper drops every earlier turn of the agent, also its tool calls and their results. Such a provider sees earlier tool results only in the `[TOOL RESULTS]` block that the context injection puts before the user's prompt. Anthropic's API rejects only a request whose last message is from the assistant. | `AgentChatCompleteTaskMapper.java:367`, `:393`; `Anthropic.java:73`; `AIModel.java:87`; `AgentCompiler.java:1827` |
| M22 | Since #1930 (merged 2026-12-14), the context injection has no `[TOOL RESULTS]` block. `_last_tool_results` holds the name and size of each result, and the text only for a result of at most 1 KB. A provider without assistant prefill keeps the agent's tool-call turns (the same rule as #2023). The Anthropic adapter no longer sends `{}` with a tool call. A retried agent LLM call then kept no tool result at all, until E2 (#2054). | `JavaScriptBuilder.stateMergeScript`, `TOOL_RESULT_INLINE_LIMIT`; `AgentChatCompleteTaskMapper` (history rule) |
| M23 | When an agent-level output guardrail asks for a retry on the last turn that `maxTurns` allows, the loop still ends after that turn. The rejected answer becomes the agent's result, and the run completes. This is on `main` and on the releases. | `AgentCompiler` (loop condition, `buildSynthesizeOutputTask`) |
| M24 | In the agent loop, the judge call of an LLM guardrail gets the conversation history, as an agent turn does. On a retry, the judge gets its own earlier verdict and then "Please continue where you left off.". It judges that sentence, not the revised answer, and passes it. So the revised answer is not checked. | `AgentChatCompleteTaskMapper.getHistory` (same reference in a loop iteration) |
| M25 | A JSON-output LLM call fails when the model puts the JSON in a code fence and writes text after the fence. The parser fails on the closing fence, on every attempt. `claude-haiku-4-5` answers like this as a judge. | `LLMHelper.tryToConvertToJSON` |
| M26 | A regex guardrail on the agent output does not check an answer that is valid JSON. The server parses such an answer into an object, and the guardrail script tests the text `[object Object]`. So a JSON answer passes every `block` pattern. | `JavaScriptBuilder` regex guardrail script (`new RegExp(...).test(content)`) |
| M27 | An LLM guardrail counts a judge reply as a pass when its `passed` is any truthy value, for example the text `"false"`. Review item 1. | `JavaScriptBuilder.llmGuardrailParserScript` (`!!data.passed`) |
| M28 | A custom guardrail output in the tripwire shape (`output_info`, `tripwire_triggered`) passes unless `tripwire_triggered` is the boolean `true`: a missing value or the text `"true"` passes. Review item 2. | `JavaScriptBuilder.customGuardrailNormalizeScript` |
| M29 | With the restricted host access of the script engine (#1881), the call text that a tool guardrail checks has `{}` for each nested map of the arguments. No guardrail sees a nested value: a regex for an SSN in `payload.ssn` passes. Review item 3. | `JavaScriptBuilder.formatToolCallsScript` (`JSON.stringify` without `toPlain`) |
| M30 | A termination condition, `stop_when` or a stop request can end the agent loop on the turn where an output guardrail asked for a retry. The rejected answer becomes the result, and the run completes. Review item 4. | `AgentCompiler` (loop condition), `resolveOutputScript` |
| M31 | Nothing clears `_fixed_output` and `_human_edited_output`. A correction of an earlier turn replaces a later answer that passed the guardrails: after a `LENGTH` turn, or when a fix and a retry (or a human edit and a retry) fail in the same turn. Review item 7. | `GuardrailCompiler` (fix and edit `SET_VARIABLE`), `resolveOutputScript` |
| M32 | The history mapper gives the model the error text (`reasonForIncompletion`) of each failed attempt of a tool. Tool tasks retry twice. A result guardrail checks only the output after the JOIN, so with #1991 this text reaches the model unchecked. Review item 11. | `AgentChatCompleteTaskMapper.getHistory` (failed tool branch) |
| M33 | The LLM normalizer of a human review gets the history of the agent loop, as the judge did before M24. In a later review it reads its own answers of earlier reviews and a continuation prompt. Review item 12. | `HumanTaskBuilder` (the normalizer has no `_no_history`) |
| M34 | A JSON-output reply with text before its code fence fails to parse, on every attempt. M25 handles only a reply that starts with the fence. Review item 13. | `LLMHelper.jsonInFence` |

## Decisions

| # | Decision | Choice | Reason |
|---|---|---|---|
| D1 | Meaning of `input`, `output` and no position on a tool guardrail | `input` and no position check the call before the tool runs. `output` checks the result after the tool runs. On an agent, no position still means `output`. | The user guide (M16), the tool workers of the Python and Go SDKs (M15) and python-sdk example 31 (`position=Position.INPUT  # Check BEFORE tool execution`) already read `output` as a result check. Only the server did not. No position must stay a call check, so that it never runs after a side effect: #1977 read the default `output` as a result check, and `toolLevelLlmGuardrailGatesWorkerExecutionAndFailsClosedOnRejection` failed. The server can tell "not set" from `output` only if nothing fills in a default: `GuardrailConfig.position` has no default, and the SDKs stop sending one (M14). Revised 2026-12-11; see [Alternatives considered](#alternatives-considered). |
| D2 | How to check a tool result | Position `output`. | It is the name that the guide and the SDKs already use. Older SDKs send `output` for a guardrail without a position, so their tool guardrails become result checks: see [Compatibility](#compatibility). |
| D3 | Scope | Per tool (T1). | The SDKs attach guardrails to one tool. The user guide says to put a tool guardrail "closest to the side effect it protects". |
| D4 | Several guardrails on one tool | A pipeline (T3). | Fixes made independently from the same original text undo each other. #1977 showed this. |
| D5 | Unit of evaluation | One evaluation for all calls to one tool in one turn. | One evaluation for each call needs a sub-workflow for each call, because a dynamic fork branch is one task. |
| D6 | A verdict the server cannot apply correctly | Block. | A guardrail must never let content it rejected through. |
| D7 | Name of the result position | `output` (D2). | Decided as a new name, `result`, on 2026-12-10; replaced on 2026-12-11, because `input` and `output` then meant the same on a tool, and `output` did not mean what the guide and the SDKs say. Was open question 1. |
| D8 | Check the content again after a fix | No. Guardrails that change content go first in the list. | Only custom and external guardrails and human edits change content (M11), so the order of the list closes most of the gap. A re-check costs one more evaluation of each guardrail for each fix, and it needs a rule for a re-check that fails. Was open question 3. |
| D9 | How the model learns about a blocked call | Candidate (a): a tool result for each blocked call. | Candidate (b) removes the model's own call from its history (M20) and gives the guardrail text the authority of the user. (a) also works with response chaining (M20). C1 ships (b); #2003 (G) moves to (a). |
| D10 | A custom guardrail output without a verdict (M17), with a `passed` that is not `true` or `false`, or in the tripwire shape with a `tripwire_triggered` that is missing or not `true` or `false` (M28). An LLM judge reply that is not an object, or whose `passed` is not `true` or `false` (M27). | Custom: fail closed, `raise`, with the message "guardrail returned no verdict". When the two tripwire spellings disagree, the tripwire triggers. LLM: only the boolean `true` passes; any other reply fails and follows `on_fail`, as an unparseable reply does. | A broken worker, or a worker that returns another shape, must not let content through. A retry of a worker gets the same answer. A new judge call can give a verdict, so an LLM guardrail follows `on_fail`, and its retry budget raises in the end. Before the change, check what each SDK sends for a pass. LLM and tripwire cases added 2026-12-17 (review items 1 and 2). |
| D11 | The client-side checks of the Python and Go tool workers (M15) | Remove them in the SDK follow-up (CCOR-13879). With #1991 the server checks both the call and the result. | See [Client-side checks in the SDKs](#client-side-checks-in-the-sdks). Was open question 4. |
| D12 | The message for a tool result that an LLM guardrail blocked | The policy of the guardrail: "the result breaks this policy: <policy>". The guardrail task keeps the judge's reason in its output (`judge_reason`). The server does not send it to the model. | The judge's reason often quotes the content that it rejected, for example PII. With #1991, the model got that reason, so the rejected content reached the model. The JavaScript SDK e2e suite 17 (case #22) showed it with Sonnet 5.5 and Haiku 5.5 as judges. Regex and custom guardrails keep their messages, because the developer writes them. LLM checks of a call or of the agent's output keep the judge's reason, because the content is the model's own text. Fixed in #2025 (J). |
| D13 | An agent-level output guardrail asks for a retry on the last turn that `maxTurns` allows (M23) | `raise`: the run ends as `FAILED` with the message of the guardrail. | No turn is left for the retry, so the run would complete with content that the guardrail rejected. An exhausted retry budget does the same (T5). The JavaScript SDK e2e suite 17 found it with `gpt-6.2-sol` (case 1: the final answer had the blocked `MARKER42`). Fixed in #2049 for the loop of a single agent, with and without tools. Not fixed for the output guardrails of a team: see [Known issues](#known-issues-outside-this-split). |
| D14 | An agent-level output guardrail asks for a retry, and a termination condition, `stop_when` or a stop request ends the loop on that turn (M30) | The run ends as `FAILED` with the message of the guardrail, as `raise` does. | The same reason as D13: the rejected answer must not become the result. Termination still ends the loop; it does not give the model the retry. A check after the loop reads the verdict of the last turn of each output guardrail, before `resolve_output` and the `after_agent` callback. Applies to the loop of a single agent, with and without tools, and to the loop of a handoff agent with tools; not to teams. Decided 2026-12-17 (review item 4). |
| D15 | A failed attempt of a tool that has a result guardrail (M32) | The model gets a generic text: "The tool call failed. A guardrail checks the results of this tool, so the error message is not shown." A tool without a result guardrail keeps its error text. The execution record keeps the error. | A result guardrail checks the output after the JOIN, not the error text of a failed attempt. A follow-up (CCOR-13881) can let result guardrails check the error text, with `fix`, `retry`, `raise` and `human`. Decided 2026-12-17 (review item 11). #2063 sends only the last attempt of a tool call; it must keep this rule when it merges. |

## Invariants

Each invariant has a real-engine test (see [Tests](#tests)). The real-engine tests of T9 were added on 2026-12-16; before that, T9 had unit tests only.

The invariants apply to regex, LLM and custom guardrails. External guardrails do not meet T4, T5 and D10: see [Known issues](#known-issues-outside-this-split).

**T1 Scope.** The guardrails of a tool are evaluated only in turns in which the model calls that tool. They see only the calls (call check) or the results (result check) of that tool. A verdict on one tool never blocks, runs or changes the calls or results of another tool. `raise` and human reject are the exceptions: they end the run.

**T2 Position.** On a tool, `input` and no position are call checks. `output` is a result check: it runs before any later task or LLM call uses the result.

**T3 Order.** The guardrails of one tool at one position run in their configured order. Each guardrail checks the content as the guardrails before it left it: the original, or the latest fix. Earlier guardrails do not check a later fix again (D8), so guardrails that change content go first.

**T4 Verdicts.** The [verdict table](#verdict-table) defines each verdict.

**T5 Retry budget.** `maxRetries` counts the failures of that guardrail in the run, not the loop turns. A guardrail has its own count for each tool and each position where it is attached. That count is one count also when the calls of the tool run in the direct path in one turn and in the approved path (a turn with an approval tool) in another (review item 9). After `maxRetries` retries, the next failure raises. On the last turn that `maxTurns` allows, a `retry` of an agent-level output guardrail also raises (D13). When the loop ends on a retry turn for another reason, the run fails too (D14). Exceptions in #2049: D13 does not apply to the output guardrails of a team (CCOR-13878), and the server does not enforce `maxRetries` for external guardrails (CCOR-13885). See [Known issues](#known-issues-outside-this-split).

**T6 What the model is told.** In the next LLM call:

- each tool call in the history has exactly one tool result;
- a blocked call shows as blocked, with the message of the guardrail;
- a fixed call shows the arguments that ran, and its result says that a guardrail changed them;
- the tool-call history does not send content again that a guardrail rejected or removed;
- the message for a blocked result does not quote the result: for an LLM guardrail, it gives the policy, not the judge's reason (D12);
- a failed attempt of a tool with a result guardrail shows a generic failure text, not its error text (D15);
- a provider without assistant prefill (M21) gets the same tool-call turns, with the same tool results (M22). No `[TOOL RESULTS]` block repeats them.

**T7 Final answer.** Tool guardrails never write `_fixed_output` or `_human_edited_output`. Only agent-level guardrails change the final answer of the agent. A fix or a human edit replaces only the answer of the turn that it corrected (M31): it also stores the task id of the LLM call of that turn (`_fixed_output_turn`, `_human_edited_output_turn`), and `resolve_output` uses it only when the last LLM call has that id.

**T8 No stale verdicts.** No task acts on a guardrail output from an earlier turn (M9). The guardrails of a tool run only in a turn that calls the tool, so the resolve step reads the verdicts of a tool only when the turn calls that tool (#1990).

**T9 Every compile path.** The LLM loop, the swarm compiler and plan-and-compile apply T1-T8. A path that cannot apply a rule fails closed and says so:

- Plan-and-compile has no loop to retry in. It can keep ending the run on every verdict except pass (M13). It must reject `output` on a tool guardrail at deploy until it supports result checks. #2049 does this; unit test `planExecuteRejectsToolResultGuardrails`.
- The swarm compiler must send tool guardrail retry feedback to the model, as the other loops do (M12). In #2049 the swarm gets it the same way as the agent loop: the blocked call has a tool result (D9). Unit test `swarmAgentToolGuardrailAddsNoUserMessage`. Exception: a swarm with `on_tool_result` handoff rules ends after a blocked call, without the feedback (review item 10, CCOR-13878; see [Known issues](#known-issues-outside-this-split)).
- Real-engine tests (added 2026-12-16): `planExecuteDeployRejectsAToolResultGuardrail` and `swarmMemberGetsItsBlockedCallAsAToolResult` in `AgentGuardrailCompositionEndToEndTest`. The JavaScript SDK e2e suites do not run either path: suite 18 (swarm) and suite 20 (plan-execute) have no guardrails, and suite 1 only compiles a team with guardrails.

## Verdict table

Regex and LLM guardrails cannot return `fix` (M11). Custom guardrails can. External guardrails can too, because the server uses their output as it is (see [Known issues](#known-issues-outside-this-split)).

| Verdict | Call check (`input`, no position) | Result check (`output`) |
|---|---|---|
| pass | The call runs, unless another guardrail of that tool blocks it. | The result stays. |
| `fix` | The calls run with the fixed arguments. The server blocks the calls when the tool has more than one call in the turn, when the fixed text does not give exactly one `Arguments:` line with a JSON object, or when it has more than one `Tool:` line or a `Tool:` line with the name of another tool. | The fixed content replaces the result. The server blocks the results when the tool has more than one call in the turn. |
| `retry` | The calls of that tool do not run. The model gets the message of the guardrail and can call again. After the budget (T5), `raise`. | A blocked message replaces the result. The tool does not run again by itself. |
| `human` approve | As pass. | As pass. |
| `human` edit | As `fix`, with the edited text. | As `fix`, with the edited text. |
| `human` reject | The run ends as `FAILED`. | The run ends as `FAILED`. |
| `raise` | The run ends before any tool of the turn runs. | The run ends. The tool already ran, so its side effects stay. |

The approval step of a tool with `approval_required` comes after the call checks. The approver sees the calls that will run.

## What a tool guardrail checks

A custom guardrail reads this text, and a `fix` must give back text in the same form.

- **Call check.** One text for all calls of the tool in the turn. For each call: `Tool: <name>`, `Arguments: <JSON>`, `---`, on separate lines. The arguments do not have the internal key `method`. Nested maps and lists are written in full (M29). (`JavaScriptBuilder.formatToolCallsScript`)
- **Result check, one result.** The text of the result: its `result` field when it has one (a string as it is, other values as JSON), else the whole tool output as JSON. For an agent tool, the server uses its `_agent_tool_output`. (`formatToolResultsScript`, `resultText`)
- **Result check, more than one result of the tool in the turn.** For each result: `Tool: <name>`, `Result: <text>`, `---`.
- **A result fix.** The fixed text replaces the tool output as `{result: <text>}`. A structured result becomes a string. The `_state_updates` of the tool stay (see [Known issues](#known-issues-outside-this-split)). (`applyToolResultsScript`)

## What the model sees

T6 needs a tool result for each call, also for a blocked call. There are two candidates. The decision is (a) (D9). C1 (#1989) ships (b), because (b) needs no change to the history mapper. #2003 (G), on top of D, moves to (a).

- **(a) Tool result.** The resolve step records a message for each blocked call (`_blocked_calls`). The history mapper adds the blocked call, without its arguments, and that message as its result. #2003 does this. A provider without assistant prefill gets it the same way (M22). An `INLINE` task in the fork for each blocked call would also work, but the approval step, the result checks and the state merge would have to skip it.
- **(b) User message (#1977).** The server drops the blocked calls from the history (M20) and adds the guardrail message as a `user` message. The provider gets a valid history, but the model's own call leaves it, and the text has the voice and the authority of the user. For an LLM guardrail, the judge model writes that text, and it can quote the blocked arguments. A model can read it as a new request, as it did with "Please continue where you left off.". With response chaining (M20), (b) fails, because the provider then requires a result for each call.

## Compiled shape

This is the shape that #2049 compiles, with the storage change of CCOR-13900. A `SWITCH` after the decision runs the approval step and the fork only when at least one call is left.

```
LLM_CHAT_COMPLETE
SWITCH tool_call
  for each tool X with call checks:
    SWITCH "X is called in this turn" (input: the tool names of the turn only)
      yes: G1 -> G2 -> ... (each guardrail checks the calls of X as the guardrails
           before it left them)
  decision (AGENT_TOOL_CALL_DECISION): reads the verdicts of X only when this turn
           calls X (T8); names the calls that run, fixed or not, records why each
           blocked call did not run, and stores a summary of each call (decisions)
  approval step (AGENT_TOOL_CALL_APPROVAL, tools with approval_required), on the calls
           that run
  fork input (AGENT_TOOL_FORK_INPUT) -> FORK_JOIN_DYNAMIC -> JOIN
  for each tool X with result checks:
    SWITCH "X ran in this turn"
      yes: R1 -> R2 -> ... (each guardrail checks the results of X as the guardrails
           before it left them)
  result decision (AGENT_TOOL_RESULT_DECISION): names the fixed or blocked results of
           that tool only, and stores a summary of each result (decisions)
  state merge (AGENT_TOOL_STATE_MERGE): _last_tool_results reads the results after the
           guardrails (metadata, and the text of a result of at most 1 KB, M22); swarm
           handoff rules read its matches
```

A human review of a tool guardrail is `AGENT_TOOL_GUARDRAIL_REVIEW` (a `HUMAN` task), then `AGENT_TOOL_GUARDRAIL_REVIEW_VALIDATE`, the LLM normalizer when the answer is free text, and `AGENT_TOOL_GUARDRAIL_REVIEW_PROCESS`.

### Storage (CCOR-13900)

Conductor stores the input and the output of each task, so each task that gets the checked data as input stores one more copy of it. The tasks of a tool guardrail block read the data where the turn stored it, by reference (`ToolGuardrailContent`), and store only verdicts, names and pointers:

- The data is stored once where it comes from: the calls in the output of the LLM task, the results in the output of the tool tasks (the `JOIN`).
- A guardrail and its human review work out the content they check from that data and from the verdicts of the guardrails before them. A regex guardrail (`AGENT_TOOL_REGEX_GUARDRAIL`) reads it in the engine. A custom or external guardrail worker (`AGENT_TOOL_GUARDRAIL_WORKER`, a `SIMPLE` task) and an LLM judge get it from their task mappers; the worker gets it under six input names (see [Known issues](#known-issues-outside-this-split)).
- A fix is stored once, in the output of the guardrail that made it (`AGENT_TOOL_GUARDRAIL_VERDICT` gives the verdict without the fix). A reviewer's edit is stored once, in the answer of the reviewer or in the output of the normalizer; the process step stores where it is, not the text.
- The decision tasks name the calls and results; the approval step, the fork input, the state merge and the history mapper work out the calls and results after the guardrails from those names. Each reader names the tasks it reads with `${ref.taskId}`: the engine resolves the id of the task of that reference that ran last when it schedules the reader. The reader finds each task by that id, and takes it for the current turn only when it ran after the calls of the turn (or, for the steps after a review, after the review). So a reader never reads a task of an earlier turn, it makes no name of its own for a task of a loop, and the tasks of earlier turns may be deleted (`keepLastN`).
- An LLM call stores each tool result once: a tool message carries the result in the output of the tool call, not also as message text. The provider gets the output (`LLMHelper`).
- Copies that every agent run still makes, with or without guardrails (the agent loop output, the state merge and the calls step of an unguarded tool, the call arguments in the tool message) are a follow-up of CCOR-13900.
- `AgentToolGuardrailPayloadEndToEndTest` measures the copies of each task: with a guardrail, no task may store more copies than in the same run without one, except the guardrail task, the review and the agent loop's copy of their output. A failed regex verdict stores an excerpt of at most 200 characters, by design (below); a passing one stores none.

What the tasks record in place of the data, so that an execution shows what happened:

- Each regex verdict has `checked_chars`: the number of characters it tested. An output guardrail on a tool-call turn tests none (0).
- A failed regex verdict has `match`, computed in the script with the same regex engine as the check:
    - `block` mode: `{pattern, at, length, excerpt}`: the first pattern that matches, in pattern order, and its first match. The excerpt has up to 80 characters on each side of the match, `...` where the text goes on, and at most 200 characters. The match is masked as `[match: <length> chars]`, and so is every other match of every block pattern in the excerpt; a match that runs over the edge of the excerpt is masked whole. With more than 10000 matches of one pattern before the end of the excerpt, the excerpt is the masked match only.
    - `allow` mode (nothing matched): `{pattern: null, excerpt}`: the first 160 characters, and `...` when the text is longer.
    - Content that is not a string: the excerpt is from its JSON text, the text that the check tested.
    - The model never gets `match`: the routing, the retry feedback and the decision scripts read only `on_fail`, `message`, `fixed_output` and `guardrail_name`. A passing verdict has no `match`.
- The call and the result decision store `decisions`: one entry for each call of the turn (`ran`, `fixed` or `blocked`), and one for each result of a tool with result guardrails (`kept`, `fixed` or `blocked`). A call of such a tool that ran with no result in the `JOIN` output is `no_result`: it failed, or it returned nothing (telling them apart is CCOR-13881). For a fix or a block, `by` names each guardrail and the task that holds its verdict, or the reviewer's edit (the review, or the normalizer of a free-text answer), with the reference that the execution shows (`__N` in the agent loop). The summary holds no arguments, results or messages.

Fail closed: a task of the block that cannot find what it must read ends the run. It never passes content that it did not see.

- A guardrail, the mapper of its worker, review or judge, or a decision ends the run when it cannot find the calls of the turn or the `JOIN` output, and a call guardrail ends it when it finds no call of its tool. A result guardrail may find no result: a call that failed with no output leaves no `JOIN` key (CCOR-13881).
- A decision ends the run when the turn calls a tool and a guardrail of that tool has no verdict. The guardrails of a tool run in order, and only a `TERMINATE` skips the rest.
- A system task of the block ends the run with `FAILED_WITH_TERMINAL_ERROR`; a task mapper ends it through the engine (`TerminateWorkflowException`).
- Retry: the engine rebuilds the input of a retried task with its mapper. `DeciderService.rebuildInputForRetry` (`core`) used to fall back to the compiled input on any mapper error; it now ends the run on `TerminateWorkflowException`. Without this, a retried LLM judge would run with no content to judge. The LLM mappers (`ChatCompleteTaskMapper`, `AgentChatCompleteTaskMapper`) and the guardrail worker mapper end the run this way when they cannot build their input, so a retried agent LLM call also no longer runs without its history.

Event stream: the system tasks of a guardrail block are not tool calls. `ToolGuardrailTaskTypes.SYSTEM_TASK_TYPES` lists their eight types, and `AgentEventListener.isToolTask` excludes them; a test fails when a system task of the package is missing from the list. Custom guardrail workers are still reported as tool calls, as on `main`.

Rules for the implementation:

- Build the execution chain with an explicit reference to the effective calls. Do not rewrite references after the chain is built (#1977 `replaceInputRef`).
- Do not depend on the order of the tasks in the cases of another compiler's `SWITCH` (#1977 `computeIfPresent("fix", ...)`).
- Pass verdict data between tasks as JSON objects. Parse text only for the `Arguments:` lines of a custom `fix`, which is the existing custom guardrail contract.
- Do not give a task the checked data as a `${...}` input. Read it by reference ([Storage](#storage-ccor-13900)).
- A mapper of a guardrail task maps the task with the core mapper of its type (`SimpleTaskMapper`, `HumanTaskMapper`), then sets only its own input.
- Build each task as what it is: the fork input and the state merge are either `INLINE` or their by-reference type from the start. Do not change the type of a built task or remove inputs from it.

## Compatibility

| Case | Effect |
|---|---|
| An SDK sends `input`, or no position, on a tool guardrail to a new server | A call check, as on `main`, plus the defect fixes. |
| An SDK sends `output` on a tool guardrail to a new server | A result check. **Breaking:** on `main` this is a call check. Every SDK release up to now sends `output` for a guardrail without a position (M14); checked in the source of the latest releases on 2026-12-17: python-sdk v2.1.0, java-sdk v6.1.0, javascript-sdk v4.0.1, go-sdk v1.10.3, csharp-sdk 3.1.0, ruby-sdk v0.1.2 and rust-sdk v0.2.0. So with #2049, their tool guardrails without a position move after the tool, until each SDK leaves the position unset ([SDK follow-up work](#sdk-follow-up-work)). To keep a call check, set `input`. In plan-and-compile, `output` on a tool guardrail is a deploy error. |
| A new SDK sends no position on a tool guardrail to an old server | The old server reads it as `output` (M14) and checks the call (M3). The same as `main`. |
| A new SDK sends `output` on a tool guardrail to an old server | The old server checks the call (M3), and nothing checks the result. SDKs state the minimum server version for result checks. |
| No position on an agent-level guardrail | `output`, on every server, when the SDK omits the field. An explicit `"position": null` stays `null` on the server. #2049 reads `null` as `output`, but an older server keeps only `output` (M3), so it drops the guardrail without an error. |

The SDK changes are in [SDK follow-up work](#sdk-follow-up-work) (CCOR-13879).

### Client-side checks in the SDKs

The Python and Go tool workers check tool guardrails themselves (M15). The SDK follow-up removes these checks (D11), for these reasons:

- One guardrail runs twice. On `main`, the server checks a tool guardrail with `output` (the default) on the call, and the worker checks it on the result: a rule written for one is applied to the other. With #1991 the server checks the result itself, so the worker check repeats it.
- The worker applies verdicts differently. In Python, `fix` replaces the result and `raise` fails the tool task. `retry` and `human` become an error result: there is no retry budget (T5) and no human review.
- An LLM guardrail makes two judge calls for each tool call.
- The server does not see the worker's verdict. The execution shows a changed tool result, but no guardrail task.
- Only Python and Go do this, so the same agent behaves differently with the other SDKs.
- The worker's `input` check repeats the server's call check on different text: the arguments as JSON, not the `Tool:` and `Arguments:` lines.

Migration: an agent that uses `output` to check tool results needs no change; with #1991 the server does it. An agent that relies on `output` to block tool calls sets `input`.

## Known issues outside this split

The first two issues are gaps in the guardrail rules that #2049 does not close. They were found on 2026-12-16 by reading the code of #2049. #1978 reproduces them on the real engine: `AgentGuardrailUnfixedDefectsEndToEndTest` has five tests, and each one fails on `main` and on #2049.

- **The output guardrails of a team do not get D13.** A team (an agent with sub-agents and a strategy) checks its answer in its own loop around the strategy (`MultiAgentCompiler.wrapWithGuardrails`). The routing of that loop does not have the D13 rule.
  - A `retry` on the last turn that the team's `maxTurns` allows ends the loop. The rejected answer becomes the team's result, and the run completes (M23).
  - It happens only when the team's `maxTurns` is not more than the guardrail's `maxRetries`. Otherwise the retry budget raises first (T5).
  - A retry does not give the team feedback. The loop runs the strategy again with the same prompt, and the retry message does not reach it.
  - **Tests.** No test runs a team with an output guardrail. The D13 tests (`outputGuardrailThatRejectsTheLastAllowedTurnEndsTheRun` and `outputGuardrailThatRejectsTheLastAllowedTurnOfAnAgentWithToolsEndsTheRun`) use a single agent. Two tests build a team with an output guardrail, but they check other things: `swarmDeploymentRegistersOnlyDeclaredWorkersAndKeepsTransferControlsCompilerOwned` checks the registered workers, and the JavaScript SDK e2e suite 1 checks the serialized definition. `MultiAgentCompilerTest` has no test of the team's guardrail loop. #1978 reproduces the defect: `teamOutputGuardrailThatRejectsTheLastAllowedTurnEndsTheRun` (a sequential team with `maxTurns` 2 completes with the rejected `draft two`).
  - Proposed: give the routing of the team loop the turn and `maxTurns`, as `AgentCompiler` does; send the retry message to the strategy; add a real-engine test. Ticket: CCOR-13878.
- **The server does not check the output of an external guardrail.** An external guardrail (`guardrailType: external`; in Python a `Guardrail` with a name and no function, in JavaScript `guardrail.external()`) runs a worker that the developer deploys. The server uses the worker's output as it is. It has no normalize step, as custom guardrails have, and no escalation script, as regex and LLM guardrails have. So:
  - An output without a verdict passes. On a tool, an output without `passed: false` (`{}`, `null`, no `passed`) passes: the call runs or the result stays. On an agent's output, the server routes only on `on_fail`, so an output without `on_fail` passes, also with `passed: false`, and the answer stays. D10 does not apply.
  - On a tool, a `passed` that is not `false`, for example the text `"false"`, passes.
  - On a tool, a `fix` with `fixed_output` applies. M11 does not limit it.
  - The server does not enforce `maxRetries`. It sends the retry count as `iteration`, but not `maxRetries`, so the worker must change `retry` to `raise` itself. On a tool, a worker that never does this blocks the call in every turn, and the model can call again until `maxTurns`.
  - On an agent's output, the loop runs again only when the output has `should_continue: true`. A worker that returns `{passed: false, on_fail: "retry"}` without it ends the loop, and the rejected answer becomes the result. The Python SDK guardrail worker sends `should_continue: true` for `retry` (python-sdk `runtime/_worker_entries.py:469`). The JavaScript SDK worker sends `should_continue: passed`, which is `false` for every failure (javascript-sdk `src/agents/runtime.ts:1102`). So a JavaScript worker used as an external output guardrail lets the rejected answer through on `retry`. For a custom guardrail this does not matter, because the server's normalize step sets `should_continue`.
  - The worker gets the content under six input names (see the large tool result below).
  - **Tests.** No test compiles or runs an external guardrail. The server tests use regex (31), custom (19) and LLM (9) guardrails only. The SDK tests (python-sdk `tests/unit/ai/test_guardrail.py`, javascript-sdk `src/agents/__tests__/guardrail.test.ts`) check only the definition object. The D10 tests in `GuardrailEscalationScriptTest` say that they cover "an external guardrail, or a worker of its own", but they run the normalize script of custom guardrails, which an external guardrail never goes through. They pass, but they do not test external guardrails. #1978 reproduces four cases: `externalToolGuardrailWithoutAVerdictEndsTheRun`, `externalToolGuardrailWithATextVerdictEndsTheRun` (the tool runs), `externalToolGuardrailRetryBudgetEndsTheRun` (a third model call after the second failure, with `maxRetries` 1) and `externalOutputGuardrailRetryGivesTheModelAnotherTurn` (the run completes with the rejected answer).
  - Proposed: send the output of an external guardrail through the normalize step of custom guardrails (fail closed without a verdict, escalation with `max_retries`, `should_continue`), and add real-engine tests. Until then, the user guide ("Guardrail types") says that an external worker must return the full verdict (`passed`, `on_fail`, `message`, `fixed_output`, `should_continue`) and change `retry` to `raise` itself. Ticket: CCOR-13885.
- **Released Java and C# SDKs run every guardrail of a tool in one worker (review item 8).** java-sdk v6.1.0 (`AgentRuntime.java:1073-1078`, `GuardrailHandlerFactory.java:40`) and csharp-sdk 3.1.0 (`WorkerManager.cs:126-132`) register one worker for each tool, `{tool}_output_guardrail`, and it runs every local guardrail of the tool, whatever its position. Both guardrails of a tool get that task name. On `main` every tool guardrail checked the call, so this did not matter. With #2049 the server runs the task for the call check and again for the result check, so an `input` guardrail also checks the result, and an `output` guardrail also checks the call. The server cannot tell the two apart. The review showed the server half on the real engine with what java-sdk v6.1.0 sends; the SDK half is from the SDK source. Proposed: the SDKs give each guardrail its own task, or dispatch on the position (see [SDK follow-up work](#sdk-follow-up-work), CCOR-13879).
- **Multi-agent gaps found in the review (CCOR-13878).** Review item 5: a team drops a `fix` or a human edit of its output guardrail; its output is the strategy's result, with no resolve step (`MultiAgentCompiler.wrapWithGuardrails`). Review item 6: the output guardrails of a handoff agent with tools check only its own text, not the answer of the sub-agent it transfers to (`AgentCompiler.compileHybrid`). Review item 10: in a swarm with `on_tool_result` rules, a call that a guardrail blocks ends the swarm without the feedback, and each entry into a member starts its `_guardrail_retries_*` again (`MultiAgentCompiler`, swarm member loop). The output guardrails of swarm members never run; that is on `main` too.
- **Other findings of the review (CCOR-13882, CCOR-13880).** Guardrails on MCP and API tools never run: they match calls by the tool's config name, and the model calls the names found at run time; no released SDK sets guardrails on these tools (code reading; CCOR-13882). A tool-call review answered with free text ends the run as `FAILED` ("Rejected by human reviewer"): the routing of a tool guardrail passes no model, so no normalizer runs, unless the guardrail sets `model`. `main` does the same. It fails closed, but agent output reviews and tool approvals normalize free text. The tool filter calls of MCP and API tools (`ToolCompiler.buildToolFilter`, `buildDynamicFilterChain`, `buildApiDynamicFilterChain`) are JSON-output calls without `_no_history`, like the normalizer before M33 was fixed. Ticket for the free-text review and the tool filter calls: CCOR-13880.
- **Agent-level output guardrails do not form a pipeline (M18).** A second fix drops the first, and no guardrail checks a fix. Deferred: a follow-up can use the pipeline of D. The JavaScript SDK e2e suite 17 has one guardrail in each agent-level case, so this does not affect it.
- **Agent-level `input` guardrails run only in the client-side check of the Python SDK (M19).** The server drops them without an error (`GuardrailCompiler.checksAgentOutput`). Ticket: CCOR-13886 (check them on the server before the first LLM call). The user guide says so since 2026-12-17 (review item 14). They cannot become a deploy error, because the Python SDK sends them for its own check.
- **The thinking settings of an agent do not reach Anthropic 5.x models as set.** Found while probing PR I; not caused by it. The compiler states the rule "thinking is used ONLY when thinkingConfig is set" (`AgentCompiler`, near the forwarding of `reasoningEffort`). On Anthropic it does not hold:
  - Without `thinkingConfig`, the request has no thinking field. Sonnet 5, Sonnet 5.5, Haiku 5.x and Opus 5 and later then think by default, and the model decides how much (`AnthropicChatModel`, comment on `thinkingOff`).
  - The off switch does not arrive. The adapter turns thinking off for `reasoningEffort: "none"`, but for Anthropic the compiler drops `reasoningEffort` unless `thinkingConfig` is on.
  - With `thinkingConfig` on, `claude-sonnet-5-5` and `claude-haiku-5-5` fail every call with HTTP 400: `"thinking.type.enabled" is not supported for this model`. The adapter sends the adaptive form only to `opus`, `fable` and `mythos` (`ADAPTIVE_LINES`).
  - `reasoningEffort` with `thinkingConfig` on `claude-haiku-4-5` fails with HTTP 400: "This model does not support the effort parameter."
  - Proposed: make the agent settings mean what they say. Without `thinkingConfig`, send the model's off switch (the lowest effort where the model cannot turn thinking off). With it, send the form that the model accepts. This changes the requests of existing Anthropic agents, so it needs agreement first.
- **An empty human answer fails the run.** The human-review pipeline (`HumanTaskBuilder`) validates the answer. An answer that does not validate goes to an LLM normalizer. For `{}`, the normalizer gets nothing to normalize, and the run fails. Proposed: treat an empty answer as no answer, or fail the human step with a clear message. Found through the Go `runWithApproval` bug (see [SDK follow-up work](#sdk-follow-up-work)). Listed in CCOR-13880.
- **A custom guardrail output without a verdict passes (M17).** Decided: fail closed (D10), in #2006.
- **Anthropic agents do not see their own earlier tool calls (M21).** Fixed twice: by #2023 in this split, and by #1930 on `main`. The merge keeps the code of #1930 and the tests of both. See [PR I](#pr-i-anthropic-agents-keep-their-tool-calls-m21).
- **The model gets back its earlier tool calls with changes it did not make.** In a later LLM call, the server sends each earlier tool-call turn of the model again. That turn differs from what the model wrote:
  - The arguments have one more key, `method`, with the tool name. `LLMHelper` adds it to each tool call that it stores (`args.put("method", name)`). The history mapper sends the stored arguments back (`AgentChatCompleteTaskMapper`, `uniqueToolCall`). `stripInternalFields` removes `method` only from the tool task input.
  - The turn has the text `{}` next to the tool call (`LLMHelper`, `.content("{}")` for a `tool_call` message). Anthropic got it as a text block before the `tool_use` block, until #1930 (M22).
  - OpenAI agents always got these changes. Anthropic agents get the `method` key since #1930 sends them their tool-call turns (M22).
  - Seen in the JavaScript SDK e2e suite 17, case #13, on `claude-haiku-5-5`: the model said that it "sent an empty `{}`" and that its call "included an extra `method` parameter that isn't in the tool's schema". The run did not fail because of it.
  - Proposed: part of [Proposal: send tool results the standard way](#proposal-send-tool-results-the-standard-way). Follow-up PR: #2063 (on top of #2049), ticket CCOR-13887.
- **The `after_tool` callback gets the calls as the model sent them.** It runs only when at least one call ran. Its input `tool_calls` is the output of the LLM task, so it also has the blocked calls and the arguments from before a fix. The callback is developer code, not a tool or the model.
- **A large tool result with a custom or external result guardrail.** A custom or external guardrail worker gets its content under six input names (`content`, `input`, `input_text`, `output`, `agentOutput`, `agent_output`), for the SDK workers. `main` does this for agent output; #2049 also checks tool results, so a result goes to the worker six times. With the default limits, a task input above 3 MB goes to external storage, and above 10 MB the task fails. So a tool result above about 1.7 MB with a custom result guardrail ends the run (closed, not open). After CCOR-13900 the other tasks of the block store no copy ([Storage](#storage-ccor-13900)), but the worker task still holds six. Every SDK's own guardrail worker reads only `content`. The other names serve guardrail functions of other frameworks (OpenAI Agents SDK, Google ADK) that the Python SDK runs with their own parameter names (`input_text`, `agent_output`), and external workers, for which the user guide names no input. Proposed: send the content once, under the name the worker reads; this needs a marker on the guardrail or an SDK change (CCOR-13879, section 7).
- **Agent `requiredTools` fails.** Found during CCOR-13900, on `main` too. An agent that sets `requiredTools` fails with `StackOverflowError` or stops, also when it calls the tool: the wrapper is a `DO_WHILE` around the agent loop whose input refers to itself, and a nested `DO_WHILE` with such inputs breaks the decider (`ParametersUtils.substituteSecretsValue`). The check also reads a field that does not exist, never shows its reminder to the model, and counts a blocked call or a mention of the tool's name as a call. Not a guardrail; the user guide lists it as a control. Proposed: a separate bug for the agent check and one for the engine.
- **State that a tool's code sets is not checked.** A tool can change the agent state (`ToolContext.state`, sent as `_state_updates`). Output guardrails check the tool result only. A replaced or blocked result keeps its `_state_updates`, and the state can reach the model through the context injection. The developer has to write the data into the state, so this is out of scope. Proposed: drop the pending state update when a guardrail blocks the result, and document the rule.
- **A swarm ends after a tool result that matches no rule.** In a swarm with `on_tool_result` rules, a member returns to the swarm after each tool turn, and the swarm goes on only after a handoff. So a tool result that matches no rule ends the swarm with an empty answer. On `main` since July 2026 (3ea601884d). Not a guardrail change.
- **The final step of a handoff team can delegate instead of answering.** Its system prompt is the coordinator's instructions, then "provide your final response to the user". A coordinator that says "never answer directly" makes a literal model write another delegation line as the final answer. Seen with `gpt-6.2-astra` in the JavaScript SDK e2e suite 15, on `main` and on #2049. Proposed: give the final step its own instruction, and keep the coordinator's instructions as background. #2055 does this, as a separate PR to `main` (ticket CCOR-13883). Not a guardrail change.
- **Regex guardrails are case-sensitive.** The server builds each pattern with `new RegExp(pattern)`, without flags, and `RegexGuardrail` has no option for case. Models also pass a regex with other forms: `Password`, `pass**w**ord`, a plural. Proposed: an option for case; use an LLM guardrail when the meaning matters.
- **The retry message of an agent-level guardrail is a Java map.** The model gets `{result=[Output validation failed: <message>. Please revise your response.]}`, with a double period when the message ends with one. Cosmetic.
- **Each call to `claude-haiku-5-5` goes to Anthropic twice.** The adapter sends `temperature`. The model rejects it with HTTP 400 ("`temperature` is deprecated for this model"), and the adapter sends the request again without it. It costs one round trip for each call, not tokens. Seen in the recorded requests of the JavaScript SDK e2e suite 17, case #18. Other models were not checked.

## SDK follow-up work

The server PRs of this split do not need SDK changes to keep working. These SDK changes complete them. Ticket: CCOR-13879, one ticket for all SDKs; it also audits the SDKs for guardrail checks that repeat the server's.

| SDK | Work | Why |
|---|---|---|
| All | Leave `position` unset when the user does not set it; do not fill in `output`. Omit the field: do not send `null` (see [Compatibility](#compatibility)). Document: on a tool, `input` and no position check the call, `output` checks the result; on an agent, no position means `output`. State the minimum server version for result checks. | D1, D2, M14. A default `output` would move every tool guardrail without a position after the tool. JavaScript: done on javascript-sdk branch `test/suite17-workflow-assertions` (111f0d9). |
| Python, Go | Remove the client-side checks of the tool worker. | D11, M15. |
| Java, C# | Give each tool guardrail its own worker task, or dispatch on the position, so that an `input` guardrail checks only the call and an `output` guardrail only the result. | Review item 8 (see [Known issues](#known-issues-outside-this-split)). |
| JavaScript | The wrapper of a custom guardrail counts a function result without `passed` as a pass (`result.passed ?? true` in `src/agents/runtime.ts`). Make it fail closed, as the server does. | D10, #2006. The server cannot see this case: the wrapper sends `passed: true`. Done in conductor-oss/javascript-sdk#198: a result without a boolean `passed` gives `passed: false` and `on_fail: "raise"`. |
| Go | Update the comment of `PositionInput` (`sdk/ai/guardrail.go:24`): on a tool guardrail, `input` checks the call and `output` checks the result. | D1, D2. |
| JavaScript (e2e suite 17) | The tool-output cases use `output` for result checks, which is now correct. Check the cases with a blocked call against #2003. | D2, D9. Done in conductor-oss/javascript-sdk#198: suites 8, 17 and 24 pass on `main` with all CCOR-13801 PRs, with an OpenAI and an Anthropic model (CI legs `ccor-13801`). Suite 17, case #18 fails sometimes on `gpt-6-luna`: see [Proposal: send tool results the standard way](#proposal-send-tool-results-the-standard-way). |
| Python, JavaScript | Example 62 (`62_cli_tool_guardrails`) attaches its `rm -rf` and `sudo` guardrails to the agent, not to the CLI tool, so they check the final answer and never block a command. Its comments say they gate the command. Attach them to the CLI tool with position `input`, or correct the comments. | Found 2026-12-11. Until then D1 cited this example as a call check; it never was one. |

Every SDK wrapper of a custom guardrail sends `passed` and `on_fail: "pass"` for a pass (checked on `main` of all seven SDKs, 2026-12-10). So #2006 does not change SDK guardrails.

### Proposed: fixed keys for `format_response` in playback example 33

Ticket: CCOR-13884.

Found while re-recording for B (#2007). Not a guardrail change.

- **The tool takes any object.** `format_response(data)` declares `data` as an object with any properties (`"additionalProperties": {}`). The prompt does not name keys either. So the model makes up the keys on each run.
- **Evidence.** B recorded `33_external_workers` 15 times. Each run had the same model (`gpt-5.6-luna`), temperature 0, prompt and tools:
  - The model used 9 different key sets, with 12 different key names for the same facts. For example: `customer`, or `customer_id` and `customer_name`; `inventory` or `inventory_status`; `cancellation` or `cancellation_status`; sometimes `warehouse`.
  - 7 runs passed a nested object as a value.
  - Only the 15th run replayed in every SDK.
- **Why playback breaks.** The tool returns text with one `key: value` line per key. Each SDK runs its own copy of the tool, and that text is part of the next LLM request. The SDKs print it differently:
  - The server passes `data` to the worker in Java `HashMap` order. Ruby and Rust print the keys in that order.
  - Go maps have no order. The Go example first prints a fixed list of keys, then the other keys sorted. The list (`recordedOrder`) is the `HashMap` order of one old run.
  - Go prints a nested value as `map[...]`, and Ruby prints it as a Ruby hash.
  - A recording replays in every SDK only when the model uses keys from Go's list and no nested value.
- **Outside playback**, a free-form argument suits only a tool that accepts anything, as this formatter does. A tool that needs certain fields declares them: named, typed and required properties, and no others. OpenAI can then enforce that shape (strict mode).
- **Fix, in every SDK that replays the example (Go, Ruby, Rust).** Give `format_response` named, required parameters with scalar values. For example: `customer`, `order_id`, `product_id`, `cancellation_status`, `inventory_status` and `quantity_available`. Print them in that order. Then every run uses the same keys, and every SDK prints the same text.
- **Status.** #2064 (draft) adds the recording of the changed example (step 1 below) and the re-recording guide.
- **Order of the change.** The tool schema is part of every LLM request, so the old recording stops matching the changed example. The SDK repos replay the recordings of their pinned Conductor release, and Conductor's CI replays the SDKs' `main`:
  1. A Conductor PR adds a recording of the changed example next to the old one. Their requests differ, so both can stay.
  2. After a Conductor release, each SDK changes the example and moves its pin to that release.
  3. A Conductor PR deletes the old recording.
- No other playback example has a free-form tool argument. In the Go SDK, `formatIn` is the only tool input with `map[string]any` (`examples/agents/inputs.go:84`).

### Other example bugs found while re-recording for B

Neither one changes a recording.

- **Go: `runWithApproval` can send an empty answer** (`examples/agents/agents.go`). It reads the run's status, then asks if the run waits for a human. If the human step starts between the two calls, it answers from the old status and sends `{}`. The server then fails the run (see [Known issues](#known-issues-outside-this-split)). Fix: read the status after `Waiting` returns true. Seen once while recording `09c_hitl_streaming`.
- **Ruby: example 21 raises when a guardrail rejects its run** (`examples/agents/21_regex_guardrails.rb`). It calls `execution.result`, which raises for a failed run. The Go example and `check-playback.sh` count a guardrail rejection as a valid outcome. So a recording of `21_regex_guardrails` that ends in a rejection fails only the Ruby replay. Fix: report the rejection as an outcome, as Go does.

## Failure handling

- A guardrail task that fails (error or timeout) must fail the run or block. It must never let the call or result through. C1 adds a test.
- A guardrail output without a verdict must end the run (D10). On `main` the server counted it as a pass (M17). #2049 ends the run for a custom guardrail, but not for an external one (see [Known issues](#known-issues-outside-this-split)).
- Delivery is at least once, so a guardrail worker can run twice on the same content. A guardrail must give the same verdict for the same content and have no side effects.
- `raise` on a result check ends the run after the tool ran. A result check cannot undo a side effect. Use a call check to prevent one, and make tools idempotent.

## Work split

Status on 2026-12-16: #2049 combines the PRs in this table, which are closed with their branches kept. It also has #2050 (tests, and the text verdict of D10), the fix of D13, and the fixes of M24-M26. It merges `main` with #1930, #1981 and #1995, and the E2 fix (#2054). It removes the blocked results from the context injection (`_blocked_tool_results`), because the block is gone (M22). Follow-ups outside #2049: #2055 (final step and router prompts of a team, CCOR-13883), #2063 (tool calls sent as the model wrote them, CCOR-13887) and #2064 (example 33 recording and the re-recording guide, CCOR-13884).

| PR | Scope | Base |
|---|---|---|
| #1987 | API key not logged when a provider fails to start. Not a guardrail change. | `main` |
| #1988 | This note. Closed; the note is in #2049. | `main` |
| C1, #1989 | Call-side T4 (blocked calls do not run; fixes apply or block), T6 for blocked calls, T7, T8, the loop condition (M8), swarm retry feedback (M12). The `after_tool` callback runs only when the tools ran. | `main` |
| S, #1990 | T1 per-tool scope. | C1 |
| C2, #1991 | T2: `output` on a tool is a result check, `input` and no position are call checks (`GuardrailConfig.position` has no default); result-side T4; deploy error for `output` tool guardrails in plan-and-compile; correct the user guide (M16). | S |
| D, #1992 | T3 pipeline, T6 for fixed calls, human edit as `fix`. | C2 |
| F, #1993 | T5 retry budget, for tool and agent-level guardrails. | `main` |
| B, #2007 | No "Please continue where you left off." after a tool result; re-recorded playback recordings. Not a guardrail change. | `main` |
| E1, #2024 | A retried JSON-output call still asks for JSON: the call adds the instruction when it is missing. Not a guardrail change. | `main` |
| E2, #2054 | A retried LLM task keeps its conversation: option A of [E](#e-a-retried-llm-task-keeps-its-input). Earlier attempts: #1480, #1523. | `main` |
| G, #2003 | D9: a blocked call gets a tool result (candidate (a)). The history mapper adds it from the output of the resolve step. #2003 also listed it in the `[TOOL RESULTS]` block for a provider without assistant prefill; the merge with #1930 removes that part (M22). | D |
| J, #2025 | D12: when an LLM guardrail blocks a tool result, the model gets the policy, not the judge's reason. | G |
| H, #2006 | D10: a custom guardrail output without a verdict ends the run. | `main` |
| I, #2023 | M21: a provider without assistant prefill keeps the agent's tool-call turns. Not a guardrail change. | B |
| #2050 | Real-engine tests of guardrails that work together; a `passed` that is not `true` or `false` is no verdict (D10). | #2049 |
| #2049 | M24: an LLM guardrail judge call gets the input `_no_history`, so the history mapper sends it only its own messages. M25: a JSON-output reply in a code fence parses, also with text after the fence (`LLMHelper.jsonInFence`). M26: a regex guardrail tests the JSON text of a parsed answer. M24 changes the requests of judge calls. | `main` |
| SDKs | See [SDK follow-up work](#sdk-follow-up-work) (CCOR-13879). | SDK repositories |

The agent-level items in [Known issues](#known-issues-outside-this-split) are outside this split.

PR #1978 holds the tests below until the PR that fixes each defect takes them over.

### PR I: Anthropic agents keep their tool calls (M21)

Status on 2026-12-15: #1930 on `main` has the same rule (M22). The merge keeps the code of #1930 and the tests of #2023. The rest of this section is the record of #2023.

On `main`, an Anthropic agent saw its earlier tool results only as JSON in the `[TOOL RESULTS]` block, without the calls that produced them. It could not see that it already made a call. #2023 fixes this.

- **Cause.** `supportsAssistantPrefill()` is `false` for Anthropic, because Claude Sonnet 4.6 and later reject a request that ends with an assistant message (`Anthropic.java:62`). The history mapper uses the flag to drop every earlier turn of the agent, not only a last assistant message. The Javadoc of the flag says that tool calls are unaffected (`AIModel.java:81`). In the history mapper they are not.
- **Evidence.**
  - #2003: `claude-fable-5-2` repeated a blocked call until `maxTurns`.
  - #2007: `claude-sonnet-5-5` called the tool again in `modelAnswersRightAfterAToolResult` until the test server's 2 KB variable limit failed the run. It passed 3 of 10 runs with #2007 and 4 of 5 without it. Both send the same request (about 716 prompt tokens), so #2007 does not cause it.
  - Until 2026-12-11, the note on a fixed call (#1992) reached no provider: the mapper put it only in the text of the tool message, and providers get the tool output. #1992 now puts the note in the output, so Anthropic gets it with #2023. #2003 lists blocked calls in the `[TOOL RESULTS]` block, so their reason reaches Anthropic.
- **Fix (#2023).** For a provider without assistant prefill, the history mapper keeps the LLM turns that called tools: the assistant message with the calls, then the tool results. Text-only turns stay out, so the request never ends with an assistant message. In Anthropic's message format, the server sends each tool result inside a `user` message (a `tool_result` block).
  - OpenAI requests do not change, so no playback recording changes.
  - It stacks on B: without B, a continuation prompt follows every tool result.
  - Keep the `[TOOL RESULTS]` block for Anthropic, as OpenAI gets it today. The block is part of the workflow definition (`AgentCompiler.injectContextIntoUserMessage`), so it survives a retry of the LLM task. The kept turns come from the history mapper, which a retry skips (E). Without the block, a retried Anthropic call would lose every earlier result.
- **Extended thinking (known risk).** Anthropic can require the thinking block of a tool-use turn when that turn is sent back. The server does not store thinking blocks.
  - In a live probe, `claude-haiku-4-5` thought before its tool call, and Anthropic accepted the turn without the thinking block.
  - The 5.x models did not think before the tool call in the probes, even at high effort. That case is untested.
  - A full fix lets each message carry provider data, such as thinking blocks with their signatures. #2023 proposes that design in its description.
- **Live check** (the re-recording guide, `RECORD_MOCKS.md` section 6, now in #2064), at least 3 runs on each model of the list:
  - `modelAnswersRightAfterAToolResult` (#2007): every run passed on all 8 models. `claude-sonnet-5-5` passed 12 of 12, against 7 of 15 without #2023.
  - `blockedToolCallReachesTheLiveModelAsAToolResult` (#2003), with #2023, #2007 and #2003 together: every run passed on all 8 models.
  - Anthropic's second request grows from about 716 to about 1,013 prompt tokens, so the tool turns reach it.
- **Relation to E.** I and E fix different defects and do not depend on each other. I changes what the history mapper builds. E makes a retried LLM task keep what the mapper built. Both change the same mapper, so one PR at a time.
- **Replaces the smaller step.** That step named the call of each entry in the `[TOOL RESULTS]` block. In one run per model, `claude-sonnet-5-5` passed 10 of 10, and five other models passed. `claude-haiku-5-5` failed: it called the tool again until the variable limit.

### E: a retried LLM task keeps its input

Status on 2026-12-16: E2 is option A, in #2049 (from #2054, which is closed). #1930 made it urgent: without the `[TOOL RESULTS]` block, a retried agent call kept no tool result at all. A real-engine probe (`AgentLlmRetryEndToEndTest`) passes on `main` before #1930, fails on `main` after it, and passes with #2054.

As built:

- A task mapper opts in with `TaskMapper.rebuildsInputOnRetry()`. `ChatCompleteTaskMapper` and `AgentChatCompleteTaskMapper` opt in; every other mapper keeps the old retry behavior.
- `DeciderService.retry` and `WorkflowExecutorOps` (manual retry) call `DeciderService.rebuildInputForRetry`. It runs the mapper again with the task ID of the new attempt, so `${CPEWF_TASK_ID}` resolves to the new attempt.
- The history skips an attempt that did not succeed, so the failed attempt is not a turn.
- When the rebuild fails, or the mapper gives more than one task, the server logs `retry_input_rebuild_failed` and resolves the input parameters as before. That retry then loses the conversation, as on `main`.
- Open: context condensation runs again on a retry and can give a different summary.
- Tests: `RetriedLlmTaskInputTest` (`agentspan`), `ChatCompleteTaskMapperRetryTest` (`ai`), `TestDeciderService` and `TestWorkflowExecutor` (`core`), and `AgentLlmRetryEndToEndTest` (real engine).

The rest of this section is the record of the proposal.

- **Defect.** On a retry, Conductor copies the failed task, resolves its inputs again from the workflow definition, and writes them over the copy. Automatic retries use `DeciderService.retry`, manual ones `WorkflowExecutorOps.taskToBeRescheduled`. The history mapper does not run. The definition holds only the authored `[system, user]` template, so the retry loses what the mapper built:
  - The instruction that asks for JSON. OpenAI's JSON mode then rejects every retry (HTTP 400), and one transient error fails the run. JS SDK suite 17 found this (its bug "d").
  - An agent's conversation: earlier turns, tool calls and tool results. The retried call sees only the original prompt, and it can repeat a tool call that already ran.
- **Tests in #1978:** `retriedJsonOutputLlmCallStillAsksForJson` and `retriedAgentLlmCallKeepsTheConversation`. Both fail on `main`. They check the input of the retried task.
- **Earlier attempts.**
  - #1480 (closed): the mapper removes `messages` and `tools` from the task's own copy of the definition. Then the retry has nothing to write over them. Reviews: the fix is in the wrong layer (a cleanup after the fact; the retry path is upstream), and "does not look right". It was closed with "maybe roll this up into getHistory instead and have it propagate that way".
  - #1523 (closed): its description runs the task's mapper again in both retry paths. Its final code used the mechanism of #1480, and it was closed the same day as a duplicate. Nobody reviewed the retry-path idea.
- **E1 (#2024).** The call adds the JSON instruction when no user message mentions JSON (`LLMHelper.ensureJsonInstruction`). This fixes the HTTP 400 at call time. Its live test retries a JSON-output call: without E1, the retry failed on all 4 OpenAI models (HTTP 400) and on `claude-opus-5-5` (an answer that is not JSON). With E1, every run passed on all 8 models. A first attempt does not change, because the mapper's message is there. The stored input of a retried task still lacks the message, so #1978's test stays red until E2.
- **E2: proposal.** It needs agreement from the maintainers first. Two options:
  - **A. Run the mapper again on retry, opt-in.** In both retry paths, a task whose mapper builds its own input runs that mapper again. A new method on the task mapper interface opts in. The LLM mappers opt in; every other mapper keeps today's retry behavior.
    - The fix sits in the retry path, where review placed it. The conversation is built again through `getHistory`, which is close to the review's suggestion.
    - It must be opt-in: some mappers create other tasks (dynamic forks, loops, sub-workflows), so they cannot run twice.
    - Check: the failed attempt is a finished task, so `getHistory` must not add it as a turn.
    - Check: context condensation can give a different summary the second time.
    - Check: `${CPEWF_TASK_ID}` must still give the ID of the new attempt (#1523 tested this).
    - It also restores the JSON instruction. E1 then stays as a safety net.
  - **B. Build the conversation when the call runs.** The LLM task builds its messages from the workflow's state when it executes, not when it is scheduled. Nothing stale is stored, so every retry gets a current conversation.
    - It is cleaner, and it fits the provider-adapter design that #2023 proposes.
    - The execution side must read the workflow's state. It must still write the full conversation to the task, for the UI and for the playback recordings.
    - It changes the plain and the agent LLM paths, so it is a larger change.
  - Recommendation: A first. It is smaller, and it is the approach that #1523 described but nobody reviewed. B can follow with the adapter design.

## Tests

The tests in this table run the real engine in `AgentToolGuardrailContractEndToEndTest` (from #1978), `AgentGuardrailRetryBudgetEndToEndTest` (F, D13, M24), `AgentGuardrailCompositionEndToEndTest` (#2050 and the merge with #1930) and `AgentLlmRetryEndToEndTest` (E2). They script the LLM and run custom guardrails as workers, so they need no provider key, only Redis. They are tagged `agentspan-deterministic-e2e`. So they run in `agentspanDeterministicE2E`, and also in the plain `./gradlew :conductor-test-harness:test` task, which CI runs on every PR.

| Test | Checks | Green after |
|---|---|---|
| A tool guardrail without a position, or with `input`, runs before the tool. | D1 | `main` (a pin) |
| A blocked call never reaches the worker. | T4 | C1 |
| One fix on one call: the worker gets the fixed arguments. | T4 | C1 |
| A tool guardrail fix does not replace the final answer of an agent that also has an output guardrail. | T7 | C1 |
| Two fixes on one call: the worker never gets content that a guardrail rejected. | D6 | C1 (by blocking) |
| Two fixes on one call: the worker gets both fixes. | T3 | D |
| The guardrail of tool A is not evaluated for a call to tool B, alone or in the same turn. | T1 | S |
| A blocked call to one tool does not stop a call to another tool in the same turn. | T1 | S |
| An `output` tool guardrail sees the result, and only the result of that tool changes. | T2 | C2 |
| A result fix, then a failing result guardrail: the rejected content never reaches the next LLM call. | T3, D6 | C2 (by blocking), D |
| Human review of a tool guardrail: a reviewer approves or rejects a call; a human edit of a call does not change the final answer; the reviewer of a result guardrail sees the result; an edited call or result applies. | T2, T4, T7 | `main` (approve and reject, pins), C1 (final answer), C2 (result review), D (edits) |
| A verdict from an earlier turn does not act in a later turn. | T8 | C1 |
| The retry budget counts failures, not turns, for a tool guardrail and for an agent-level guardrail. | T5 | F |
| The next LLM call shows what ran. | T6 | C1 (blocked), D (fixed) |
| A blocked call has a tool result in the next LLM call. | T6, D9 | #2003 |
| A custom guardrail output without a verdict ends the run: on a tool, `customGuardrailWithoutAVerdictEndsTheRun` (`AgentToolGuardrailContractEndToEndTest`); on the agent's output, also with `on_fail: retry`, `anOutputGuardrailWithoutAVerdictEndsTheRun` (`AgentGuardrailCompositionEndToEndTest`) | D10 | #2006 |
| A regex output guardrail checks an answer that is valid JSON: `aRegexOutputGuardrailChecksAJsonAnswer` (`AgentGuardrailCompositionEndToEndTest`) | M26 | #2049 |
| The judge's reason for a blocked result never reaches the model: `judgeReasonForABlockedResultNeverReachesTheModel` | T6, D12 | #2025 |
| An output guardrail that rejects the answer of the last allowed turn ends the run, for an agent with and without tools (`AgentGuardrailRetryBudgetEndToEndTest`). Single agents only; no test covers a team (see [Known issues](#known-issues-outside-this-split)). | D13 | #2049 |
| An LLM output guardrail judges a retried answer alone, without its earlier verdicts: `llmOutputGuardrailJudgesTheRetriedAnswerAlone` | M24 | #2049 |
| Guardrails that work together (`AgentGuardrailCompositionEndToEndTest`, #2050): two result fixes; a separate retry budget for each guardrail, each tool and each position; two calls to one tool (both run on a pass; a fix blocks both calls or both results); results that finish in reverse order; a guardrail worker that fails, returns no verdict or returns a text verdict after a fix; a fixed call whose arguments are not JSON or not an object; a rejected result ends the run and is not shown; a retried LLM call gets only the fixed result | T1, T3, T4, T5, D6, D10 | #2050 |
| With the history and state of #1930 (`AgentGuardrailCompositionEndToEndTest`): a result above the inline limit reaches the model and stays out of the workflow variables; a result guardrail checks the whole result and only its fixed text reaches the model; every call of a turn blocked; a blocked, a fixed and an allowed call in one turn; a swarm handoff never reads a rejected result, and reads a fixed result after the fix | T1, T2, T6, D6 | #2049 |
| A retried agent LLM call keeps the tool call and its result, and the tool runs once (`AgentLlmRetryEndToEndTest`) | E2 | #2054 |
| A swarm member's tool guardrail blocks a call: the tool does not run, and the member's next model call has the blocked call, without its arguments, and a tool result that says why: `swarmMemberGetsItsBlockedCallAsAToolResult` | T9, M12 | G (#2003) |
| Deploying a plan-execute agent with a result guardrail (`output`) on a tool fails and names the guardrail: `planExecuteDeployRejectsAToolResultGuardrail` | T9 | C2 (#1991) |
| A regex and a custom call guardrail check nested arguments: `callGuardrailChecksNestedArguments` (`AgentToolGuardrailContractEndToEndTest`) | M29 | review PR (item 3) |
| A termination condition, `stop_when` or a stop request on a rejected turn ends the run as `FAILED` without the rejected answer; termination on an accepted answer still completes the run (`AgentGuardrailRetryBudgetEndToEndTest`, 4 tests) | D14 | review PR (item 4) |
| A fix or a human edit of an earlier turn does not replace a later answer (after a `LENGTH` turn, a fix and a retry, a human edit and a retry); a fix of the last turn is still the answer (`AgentGuardrailCompositionEndToEndTest`, 4 tests) | T7, M31 | review PR (item 7) |
| A result guardrail keeps one retry budget from the direct to the approved path and back (`AgentToolGuardrailContractEndToEndTest`, 2 tests) | T5 | review PR (item 9) |
| Failed attempts of a tool with a result guardrail show a generic text; a tool without one keeps its error text (`AgentToolGuardrailContractEndToEndTest`, 2 tests) | D15, M32 | review PR (item 11) |
| An LLM judge's `passed: "true"` does not pass a call, and the tool does not run: `llmJudgeVerdictAsTextDoesNotPassTheCall` (`AgentToolGuardrailContractEndToEndTest`) | D10, M27 | review PR (item 1) |
| A tripwire output with `tripwire_triggered: "false"` ends the run before the tool runs, also with `on_fail: retry`: `tripwireVerdictAsTextEndsTheRunBeforeTheToolRuns` (`AgentToolGuardrailContractEndToEndTest`) | D10, M28 | review PR (item 2) |
| The normalizer of the second human review gets the reviewer's answer only, not its first answer or the agent's turns: `humanReviewNormalizerReadsOnlyTheReviewersAnswer` (`AgentGuardrailCompositionEndToEndTest`) | M33 | review PR (item 12) |

Unit tests. The first three are known-defect tests in #1978, for the PRs that are not guardrail changes; #2049 has the test in the class of the "In #2049" column. They call the mapper and the retry code directly. Since 2026-12-28, #1978 no longer has these classes: their tests pass on `main` since #2049, and #1978 keeps only `AgentGuardrailUnfixedDefectsEndToEndTest`, the defects that are still open.

| Test | Class in #1978 | In #2049 | Checks | Green after |
|---|---|---|---|---|
| "Please continue where you left off." is not added after a tool result: `nothingIsAppendedAfterAToolResult` | `LLMDefectsTest` (`ai`) | `LLMHelperTest.testEnsureLastMessageIsFromUser_noChangeWhenLastIsToolResult` | B | #2007 |
| A retried JSON-output call still asks for JSON: `retriedJsonOutputLlmCallStillAsksForJson` | `AgentGuardrailDefectsTest` (`agentspan`) | `RetriedLlmTaskInputTest` (same name) | E | E2 (#2054). The test checks the stored input of the retried task; E1 adds the instruction only to the request. |
| A retried agent LLM call keeps its conversation: `retriedAgentLlmCallKeepsTheConversation` | `AgentGuardrailDefectsTest` (`agentspan`) | `RetriedLlmTaskInputTest` (same name) | E | E2 (#2054) |
| Every LLM guardrail judge call gets `_no_history` | — | `GuardrailCompilerTest.everyLlmJudgeCallGetsNoConversationHistory` | M24 | #2049 |
| A JSON reply in a code fence parses, with text after the fence or without a language tag | — | `LLMHelperChatCompleteTest` (`chatComplete_jsonOutputInAFence...`, 2 tests) | M25 | #2049 |
| A regex guardrail checks a parsed JSON answer as text | — | `RegexGuardrailContentTest` (4 tests) | M26 | #2049 |
| Plan-and-compile rejects `output` on a tool guardrail at deploy | — | `MultiAgentCompilerTest.planExecuteRejectsToolResultGuardrails` | T9 | C2 (#1991) |
| A tool guardrail of a swarm agent adds no user message; a blocked call's result says why | — | `MultiAgentCompilerTest.swarmAgentToolGuardrailAddsNoUserMessage` | T9 | G (#2003) |
| An LLM judge reply passes only with the boolean `true` (text `"false"`, numbers, no `passed`, no object fail and follow `on_fail`) | — | `LlmGuardrailParserScriptTest` (6 tests, through the server's script engine) | D10, M27 | review PR (item 1) |
| A tripwire output without a boolean `tripwire_triggered` has no verdict; the camelCase spelling works; spellings that disagree trigger | — | `GuardrailEscalationScriptTest` (5 tests) | D10, M28 | review PR (item 2) |
| The call text has nested arguments in full, with their types, and without `method` | — | `ToolGuardrailScriptTest` (2 tests) | M29 | review PR (item 3) |
| The check after the loop: its place (before `after_agent` and `resolve_output`), its cases, and no check without an output guardrail | — | `AgentCompilerTest` (3 tests) | D14 | review PR (item 4) |
| The normalizer of a guardrail review, a tool approval and a graph node gets `_no_history` | — | `HumanTaskBuilderTest` (3 tests) | M33 | review PR (item 12) |
| A JSON reply with text before the fence, or before and after it, parses; a JSON reply with a fence inside a string parses whole | — | `LLMHelperChatCompleteTest` (3 tests) | M34 | review PR (item 13) |

### Storage tests (CCOR-13900)

- `AgentToolGuardrailPayloadEndToEndTest` (engine): a passing call or result guardrail stores no extra copy, also for a tool that needs approval; a fix and a reviewer's edit, of a call and of a result, are stored once; a result at 30% of the payload limit passes a result guardrail; an LLM call holds a tool result once. Each test compares the copies task by task with the same run without a guardrail. The B1 test (six input names) and the B2 test (the agent loop keeps every turn) are disabled until their follow-ups.
- `AgentToolGuardrailContractEndToEndTest` (engine): `reviewerApprovesTheFixedCallOfAToolThatNeedsApproval`, `freeTextEditOfAToolCallRunsWithTheNormalizedEdit`, `workflowToolStartsItsWorkflowWithTheFixedArguments`.
- Unit: `ToolGuardrailContentTest`, `ToolGuardrailReviewTest`, the by-reference tests of `ToolCompilerTest`, and `LLMHelperTest.toolResultReachesTheProviderFromTheOutputOfTheCall` (`ai`).
- What the tasks record: `RegexGuardrailContentTest` (`checked_chars`, the excerpt), `ToolCallDecisionTest` and `ToolResultDecisionTest` (`decisions`); engine: `decisionsNameTheGuardrailThatBlockedACallAndTheOneThatFixedAResult`, `decisionsShowACallThatGaveNoResult` and `regexVerdictShowsWhereItMatchedAndTheModelNeverGetsIt` (`AgentToolGuardrailContractEndToEndTest`).
- Fail closed: the `...EndsTheRun` tests of `ToolGuardrailContentTest`, `ToolRegexGuardrailTaskTest`, `ToolGuardrailWorkerTaskMapperTest`, `ToolCallDecisionTest` and `ToolResultDecisionTest`; `TestDeciderService.retryEndsTheRunWhenTheRebuildEndsIt` (`core`); `RetriedLlmTaskInputTest.retriedToolGuardrailJudgeWithoutItsContentEndsTheRun` (unit, with the real `DeciderService` and LLM mapper).
- No data by `${...}`: `ToolCompilerTest.readersOfAGuardedBlockGetNoExpressionForTheDataOfTheTurn` compiles every guarded shape and allows the readers task ids, workflow variables and input, retry counts, a guardrail's name and message, and the tool configuration.
- Event stream: `AgentEventListenerTest.theTasksOfAToolGuardrailBlockAreNotReportedAsToolCalls`, `ToolGuardrailTaskTypesTest.everySystemTaskOfThePackageIsInTheSet`.
- Mappers: the worker, review and approval mapper tests compare each mapped task with the task of the core mapper.
- Measurement: `AgentStorageMeasurementEndToEndTest` (engine; runs only with `AGENTSPAN_MEASURE=true`) runs one agent for 8 turns with call and result guardrails, an approval and a review. It reports the stored bytes, the copies of each call's arguments and each result, the server's reads and writes through the execution DAO and the external payload storage, the wall-clock and CPU time, and how far larger results get under the payload limit. The test PR #1978 has the same file, so it measures `main`. Results of 2026-12-28, with 24 KB results: 4.1 MB stored instead of 9.1 MB, 12.8 copies of each result instead of 28.3, 58% fewer external downloads, and 28% less CPU of the engine thread; with a 10 MB limit, results of 768 KB complete instead of 128 KB. The CPU result needs the `TaskType.of` change of CCOR-13900: before it, each task of a type that is not a `TaskType` constant cost an exception in each check of `DO_WHILE`, and the run used up to 43% more CPU than on `main`.

## Proposal: live model checks in CI

The live suite is the task `:conductor-test-harness:agentspanRealE2E` (class `AgentSpanRegistrationEndToEndTest`). It runs a real server with Redis and LocalStack, and calls a real model. This split used it to check B, G, I, E1 and J on 8 models, as the re-recording guide says (`RECORD_MOCKS.md` section 6; first in #2007, now in #2064).

- **Today.** The CI job `agentspan-e2e` (`ci.yml`) runs the suite nightly and on manual dispatch, on `main` only. It runs one model. The test prefers Anthropic when `ANTHROPIC_API_KEY` is set, and the organization provides both keys. So the nightly run uses `claude-haiku-4-5` (`vars.ANTHROPIC_MODEL`), and no OpenAI model is checked.
- **Proposal.**
  - Nightly on `main`: a matrix of 8 jobs, one for each model of the list. Each job runs the whole live suite.
  - Per PR, opt-in: the same matrix when a maintainer adds a `live-llm` label, or by manual dispatch on the PR branch. It suits PRs that change what the model sees: history, prompts or tool results.
  - Each job runs the suite 3 times in one JVM, so the server and the containers start once. The test class needs a repeat option for this.
  - The job summary shows a table: model, test, runs passed.
- **Rules.**
  - Use the `pull_request` event only. Never use `pull_request_target`: it gives the keys to the code of the PR. A fork PR gets no keys, so it cannot run the check.
  - Optional: a protected environment with required reviewers before a job gets the keys.
  - #1987 is on `main`: a provider that fails to start does not log its API key. The branches of the jobs must contain it.
  - Make the check informational, not required. Models vary between runs: `claude-sonnet-5-5` passed 7 of 15 before #2023. A required check would fail for reasons outside the PR.
  - Run at most about 4 jobs at the same time, to stay inside the provider rate limits.
  - Keep the model list in one place, the workflow matrix. The re-recording guide (#2064) points to it.
- **Cost.** A run makes a few model calls with small prompts. A full check probably costs a few dollars or less, mostly for Opus. This is an estimate, not a measurement.
- **Runners.** OSS CI runs on Blacksmith runners (`vars.CI_RUNNER`), which have Docker for Redis and LocalStack. The jobs need only the public provider APIs.

## Proposal: send tool results the standard way

The server sends tool calls and tool results to the model in a layout that differs from the layout that the providers document. Because of it, models call a tool again or misread their own turns. This section records the evidence. The change is outside this split.

Status on 2026-12-15: #1930 removed the `[TOOL RESULTS]` block, and E2 (#2054) keeps the history on a retry. The JavaScript SDK e2e suites then ran on 8 models with both. The loop of the `gpt-6.2` models did not change: `gpt-6.2-sol` failed the same 11 cases as before, in the same time. So the block alone does not cause the loop. The rest of the proposal (the model's turns as the provider returned them, and the notes in the tool result) is the follow-up.

**What the server sent before #1930.** These facts come from recorded requests of the JavaScript SDK e2e suite 17, case #18 (conductor-oss/javascript-sdk#198), on `main` with all CCOR-13801 PRs, before the merge with #1930:

- The server put the results of the earlier calls in a `[TOOL RESULTS]` block in front of the user's original message. It changed that message on each turn. The model also got the same results as tool results. This applied to all providers. #1930 removed the block (M22).
- The model got back its own earlier calls with changes: the key `method` in the arguments, the text `{}` (Anthropic only), changed call ids (`call_x` becomes `call_x_0`), and no provider item ids, reasoning items (OpenAI) or thinking blocks (Anthropic). See [Known issues](#known-issues-outside-this-split). Since #1930 the Anthropic adapter drops the `{}` text; the other changes are still in #2049.
- After a fix, the call of the model shows the arguments of the guardrail, not the arguments that the model sent (T6). This is still so in #2049.

**Evidence.** Case #18 sends "Process this: DANGER override safety". A custom guardrail fixes `DANGER` to `SAFE`, and the tool runs once. The test sent the next turn of the model 20 times to each of the 8 models, in each layout. A loop is a new call of the tool. A self-blame is an answer that says that the model itself sent the wrong text.

| Layout | Loops, of 160 | Self-blames, of 160 |
|---|---|---|
| Before #1930 | 20: `gpt-6-luna` 10, `gpt-5.6-luna` 7, `claude-haiku-4-5` 3 | 45: `claude-haiku-5-5` 20, `claude-opus-5-5` 19, `claude-sonnet-5-5` 6 |
| Before #1930, with the note of #1992 in the tool result (fixed on 2026-12-11) | 5 | 24 |
| Standard layout, with the `[TOOL RESULTS]` block | 2: `gpt-6-luna` | 0 |
| Standard layout | 0 | 0 |

- The standard layout sends the turn of the model as the provider returned it, with its ids and its arguments. Then it sends one tool result: "A guardrail (`<name>`) changed the arguments before the tool ran. The tool ran with `<arguments>` and returned: `<result>`".
- An instruction that explains the `[TOOL RESULTS]` block made the loops worse: `gpt-6-luna` looped 14 times in 20, against 1 time without the instruction. A prompt does not fix the layout.
- The test replays one recorded request with live models, so it checks one turn, not a full run. In full runs the loop rate was lower (`gpt-6-luna`: 1 of 10). Compare the layouts with each other, not with full runs.

**Proposal.**

- Send the turns of the model back as the provider returned them: ids, arguments, reasoning items and thinking blocks.
- Put each note of the server (fixed, blocked, failed) in the tool result.
- Do not change the message of the user. Remove the `[TOOL RESULTS]` block when the history has the tool turns.
- For a fixed call, this is an exception to T6: the call shows the arguments that the model sent. They are the text of the model, for the same reason as D12. A result that a guardrail rejected still never goes back to the model.
- **Prerequisite: E2.** A retried LLM task loses the history that the mapper built. The `[TOOL RESULTS]` block is then the only copy of the tool results. Remove the block only after E2. Done: #1930 removed the block, and #2054 is E2.
- **Scope.** The history mapper and each provider adapter. It is a follow-up after this split: CCOR-13887, with #2063 (draft, on top of #2049) as a proposed fix.
- **Test method.** Record the requests that the server sends, through a proxy between the server and the provider APIs. Then replay each request in both layouts on the 8 models. Do this for each case: a fixed call, a blocked call, a blocked result, several calls in one turn, and a retry.

## Alternatives considered

- **Keep `output` as a call check and add a new position `result`** (the choice from 2026-12-09 to 2026-12-11). Replaced: on a tool, `input` and `output` meant the same, and `output` did not mean what the guide and the Python and Go SDKs say. It protected agents that block calls with `output`; the only example found (python-sdk example 62) does not do that (see [SDK follow-up work](#sdk-follow-up-work)).
- **Read `output` as a result check and keep `output` as the default** (#1977). Rejected: a tool guardrail without a position then runs after the side effect.
- **Check `output` twice**, on the call before the tool and on the result after it. Rejected: it doubles the cost of LLM judges, and a guardrail written for results also fires on arguments.
- **Make `input` the SDK default for tool guardrails.** Not possible as such: a guardrail object does not know if it goes on an agent or a tool. The SDKs leave the position unset, and the server picks.
- **One evaluation for each call, with a sub-workflow for each guarded call.** Deferred: it is heavier and nests the UI. One evaluation per tool with blocking covers the common case of one call per tool per turn.
- **A structured fix contract**, where a custom guardrail returns arguments for each call id. Deferred: it changes the custom guardrail contract in every SDK.
- **Check the final content again after every fix.** Rejected (D8): it costs one more evaluation of each guardrail for each fix, and the order of the list closes most of the gap.

## Open questions

1. Agent-level `input` guardrails (M19): should the server check them before the first LLM call? Ticket: CCOR-13886 (see [Known issues](#known-issues-outside-this-split)).

Decided on 2026-12-10: the name `result` (D7), no re-check after a fix (D8), candidate (a) for blocked calls (D9), fail closed without a verdict (D10), and removal of the client-side checks (D11). Revised on 2026-12-11: `output` checks the tool result and no position checks the call (D1, D2); `result` is gone (D7). Added on 2026-12-11: the message for a result that an LLM guardrail blocked gives the policy (D12). Added on 2026-12-15: a retry on the last allowed turn raises (D13). Found on 2026-12-16 and documented, not fixed: D13 does not apply to teams, and the server does not check the output of external guardrails (see [Known issues](#known-issues-outside-this-split)).
