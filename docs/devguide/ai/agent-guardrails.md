---
description: "Add guardrails to Conductor agents to validate inputs, constrain model output, block unsafe tool calls, and pause risky actions for human approval."
---

# Agent Guardrails

<section class="integration-hero integration-hero--guardrails" aria-label="Agent guardrails">
  <p>A <strong>guardrail</strong> is a check that runs as part of the agent's execution, at the point where something could go wrong. It can validate an incoming request, constrain what the model returns, block unsafe tool arguments, or hold a consequential write until a person approves it. Because each guardrail is a durable step in the run, its verdict is recorded alongside everything else the agent did.</p>
  <img class="integration-hero__diagram" src="../../assets/images/ai/agent-guardrails.png" alt="A request passes input and output guardrails around an agent; a tool-input guardrail and human approval protect a consequential write." loading="lazy" />
  <div class="integration-action-grid integration-action-grid--three">
    <a class="integration-action-card" href="#choose-the-closest-enforcement-point">
      <span class="integration-action-card__title">Place the control</span>
      <span>Put policy at the input, output, or tool boundary where it is enforceable.</span>
    </a>
    <a class="integration-action-card" href="#outcomes-on-failure">
      <span class="integration-action-card__title">Choose the outcome</span>
      <span>Retry, fail, repair, or pause for a reviewer with a durable record.</span>
    </a>
    <a class="integration-action-card" href="human-in-the-loop.html">
      <span class="integration-action-card__title">Design human review</span>
      <span>Use a durable approval point before an email, payment, command, or write.</span>
    </a>
  </div>
</section>

Use guardrails with **Conductor Agents** authored through the SDK. For a declarative workflow built directly from `LLM_CHAT_COMPLETE`, MCP, `HUMAN`, and control-flow tasks, compose the same policy explicitly with schemas, `SWITCH`, `JSON_JQ_TRANSFORM`, and `HUMAN`. See [Durable Adaptive Graphs](dynamic-workflows.md) for that pattern.

## Choose the closest enforcement point

| Need | Put the control here | Typical action |
|---|---|---|
| Reject unsafe user input before the model sees it | Agent input guardrail (see the note below) | Block or return a safe response |
| Keep a model response within policy | Agent output guardrail | Retry, terminate, repair, or ask a reviewer |
| Prevent a dangerous side effect | Tool input guardrail (position `input`, or no position) | Reject the call before the tool runs |
| Validate data returned by a tool | Tool output guardrail (position `output`) | Block, repair, or escalate the result before the model sees it |
| Require review before a consequential action | Tool approval or a `HUMAN` task | Pause until an operator decides |

Tool-input guardrails are the critical boundary for writes. Do not rely on prompt instructions alone to protect a database mutation, shell command, payment, email, or GitHub write.

The server does not run agent-level input guardrails yet. It compiles only the output guardrails of an agent, and it drops an agent guardrail with position `input` without an error. Only the Python SDK checks agent input guardrails, in its own worker. To check what reaches a tool, use a tool input guardrail.

On a tool, position `input` checks the tool call before the tool runs. Position `output` checks what the tool returned, after it ran: a `raise` then ends the run, but the side effects of the tool stay. A tool guardrail without a position checks the call. A guardrail checks only the calls and results of its own tool.

Older servers checked every tool guardrail before the tool ran, whatever its position. The SDK releases send position `output` for a guardrail without a position, so on this server their tool guardrails check results. This is true of python-sdk v2.1.0, java-sdk v6.1.0, javascript-sdk v4.0.1, go-sdk v1.10.3, csharp-sdk 3.1.0, ruby-sdk v0.1.2, rust-sdk v0.2.0 and the releases before them. To keep checking the call, set position `input` on the tool guardrail.

A plan-and-compile (`plan_execute`) agent cannot check tool results yet: deploying one with a tool guardrail in position `output` fails, and the error names the guardrail. With the SDK releases above, a tool guardrail without a position is also sent as `output`, so set position `input` on the tool guardrails of a plan-and-compile agent.

The released Java (v6.1.0) and C# (3.1.0) SDKs run all the guardrails of a tool in one worker, whatever their position. On this server that worker runs for the call and again for the result, so an `input` guardrail also checks the result, and an `output` guardrail also checks the call. Until those SDKs change, put guardrails of only one position on each tool.

## Guardrail types

Conductor Agent definitions support four guardrail implementations:

| Type | Best for | Execution shape |
|---|---|---|
| Regex | PII patterns, formats, allowlists, known dangerous strings | Deterministic server-side check |
| LLM | Tone, groundedness, policy interpretation, semantic quality | A second model evaluates a policy at temperature zero |
| Custom | Domain policy that needs application state | A registered Conductor worker |
| External | A centrally managed policy service | An existing worker selected by name |

Regex guards run in `block` mode by default: a pattern match fails the check. Use `allow` mode when the content must match at least one allowed pattern, such as a constrained output format. Keep regexes narrow and deterministic; an allowlist for structured tool arguments is usually better expressed as a custom guardrail that parses the arguments by field.

An LLM guardrail receives the candidate content and a policy, then must produce a JSON pass/fail decision. Treat it as a semantic check, not a replacement for deterministic access control. Do not send credentials or raw sensitive records to an LLM judge; validate a redacted representation instead. (Note: using `LLMGuardrail` with the Python SDK requires the `litellm` package: `pip install litellm`).

Custom and external guards become `SIMPLE` tasks. Register their task definitions and run an idempotent worker before deploying the agent; otherwise the guardrail task cannot be completed.

The server checks the output of a custom guardrail worker: an output without a `true` or `false` verdict ends the run. It does not check the output of an external guardrail worker. It uses that output as it is, so the worker must return the full verdict itself:

- `passed`: `true` or `false`, and `on_fail` when it fails. On a tool, an output without `passed: false` counts as a pass. On an agent's output, the server reads only `on_fail`: an output without it counts as a pass, also with `passed: false`.
- `message` when it fails, and `fixed_output` for a fix.
- `should_continue: true` with `on_fail: retry` on an agent's output. Without it, the agent ends with the rejected answer.
- `on_fail: raise` instead of `retry` when its retry limit is reached. The worker gets the retry count as `iteration`; the server does not enforce `maxRetries` for an external guardrail.

## Outcomes on failure

Every guardrail declares an `onFail` policy:

| Outcome | Behavior |
|---|---|
| `retry` | Add the failure feedback to the conversation and let the model produce another attempt, up to `maxRetries`. When the budget is spent, the next failure raises. On a single agent, an output guardrail's `retry` on the last turn that `maxTurns` allows also raises, and so does a `retry` on a turn that a termination condition, `stop_when` or a stop request ends: a rejected answer never becomes the result. |
| `raise` | Terminate the agent execution as failed. Use for non-negotiable policy violations. |
| `fix` | Accept a corrected `fixed_output` from a custom guardrail. On an agent's output, the fix replaces the answer of its own turn only: when the loop goes on and a later answer passes, the later answer is the result. |
| `human` | Pause at a durable review step; the reviewer can approve, edit, or reject the output. An edit, like a fix, replaces the answer of its own turn only. |

An LLM guardrail passes only when the judge returns `passed` as the boolean `true`; any other reply, also the text `"false"` or `"true"`, fails and follows `onFail`. A custom guardrail that returns the tripwire shape (`output_info`) must return `tripwire_triggered` as `true` or `false`; otherwise the run ends.

When a tool with an output guardrail fails, the model does not get the error message of the failed attempt, because no guardrail checks it. It gets a short text that says the call failed. The execution history keeps the error.

Use `retry` only when another generation could plausibly satisfy the rule. Regex and LLM guards are validation checks, not rewriters; use a custom guardrail when a deterministic repair is required. A human outcome applies to output review, not input validation.

## Example: protect a write-capable tool

This Python Agent SDK example blocks card-number-shaped text before an email tool can run. To check what a tool returns instead, a tool guardrail uses position `output`.

```python
from conductor.ai.agents import OnFail, Position, RegexGuardrail, tool

no_card_data = RegexGuardrail(
    patterns=[r"\b(?:\d[ -]?){15}\d\b"],
    name="no_card_data_in_email",
    position=Position.INPUT,
    on_fail=OnFail.RAISE,
    message="Refusing to send payment-card data by email.",
)

@tool(guardrails=[no_card_data], approval_required=True)
def send_email(to: str, subject: str, body: str) -> dict:
    # Invoke the approved mail integration here.
    return {"status": "sent", "to": to}
```

This has two independent controls: the guardrail rejects unsafe arguments before the tool call, and `approval_required=True` creates a human decision point for an otherwise acceptable write. The tool should still be idempotent because retries and ambiguous network failures can occur around external side effects.

Tool guardrails and `approval_required` work on every tool type that the model calls by name: worker tools, HTTP, agent and workflow tools, human, media, RAG and web tools. An MCP tool or an API tool stands for a whole server: its guardrails and its `approval_required` apply to every tool that the server lists at run time. The `Tool:` line that a guardrail checks names the tool that the model called, for example `Tool: create_issue` for a GitHub MCP server. When two servers list a tool with the same name, the guardrails of both tools check its calls. When the guardrails of more than one tool check the same call or result, a block by any of them blocks it, and a fix applies only when all of them make the same fix. To fix the calls or results of a server, put all of its guardrails on one tool.

## Bound what the agent can do

Guardrails are one layer of a larger policy boundary:

- Define tool input and output schemas so malformed arguments are rejected before execution.
- Set `maxCalls` per tool, `maxTurns` per agent, and task or agent timeouts to bound work and cost.
- Use the plan-and-compile path's known-tool allowlist to reject plans that reference undeclared tools.
- Restrict multi-agent handoffs with `allowedTransitions`, and require declared tools with `requiredTools` where the process depends on a mandatory check.
- For CLI/code execution, use a small command allowlist, disable shell execution unless necessary, and set a short timeout.
- Declare credentials on the agent or tool so they resolve at execution time. Do not pass secrets in prompts, workflow inputs, or ambient worker environment variables.
- Use `maskedFields` to redact sensitive input or output fields from execution history and the UI.

For direct workflow definitions, make the same constraints visible in the graph: validate the model plan, branch only to allowlisted tasks, cap `DO_WHILE` and `FORK_JOIN_DYNAMIC`, and put a `HUMAN` task before an external write.

## Verify the guardrail itself

Test both a passing and a failing case. A good release gate verifies that:

1. Unsafe input never reaches the tool.
2. A blocked output cannot reach a caller or a write task.
3. The retry budget stops when exhausted.
4. A human reviewer can approve, edit, and reject the durable pause.
5. The expected guardrail event appears in the execution history.

Use [Agent Evals](agent-evals.md) to turn those checks into repeatable CI cases.

## Next steps

- **[Production Agent Architecture](production-agent-architecture.md)** — connect these controls to evaluation, deployment, recovery, and operations.
- **[Agent Evals](agent-evals.md)** — Test routing, tool use, guardrail behavior, and output quality before release.
- **[Human-in-the-Loop](human-in-the-loop.md)** — Durable approval patterns for consequential actions.
- **[Durable Adaptive Graphs](dynamic-workflows.md)** — Guard an adaptive workflow built directly from native tasks.
- **[Failure Semantics](failure-semantics.md)** — Retry, cancellation, and idempotency behavior around side effects.
