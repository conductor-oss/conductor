---
description: "Workflow tools — let a Conductor Agent start a workflow that is already registered, check it, wait for it, cancel it or retry it, as tools."
---

# Workflow Tools

A **workflow tool** lets a [Conductor Agent](conductor-agents.md) use a workflow that is already registered on the server. The agent names the workflow; the LLM calls it like any other tool. Use it for work that a workflow already does well and that can take a while: start a server, run a deployment, export a dataset.

The server starts the workflow as a separate execution, not as a sub-workflow of the agent. No worker runs for the tool itself.

## Add a workflow tool

In the Python SDK, use `workflow_tool`:

```python
from conductor.ai.agents import Agent, workflow_tool

sre = Agent(
    name="sre",
    model="openai/gpt-4o",
    instructions="Start servers with start_server, then wait for them.",
    tools=[workflow_tool("start_server", sync_wait_seconds=2)],
)
```

In an agent definition, the tool has the type `workflow`. Only `workflowName` is required:

```json
{
  "name": "start_server",
  "toolType": "workflow",
  "config": {
    "workflowName": "start_server",
    "version": 3,
    "syncWaitSeconds": 2,
    "retryCount": 2,
    "retryDelaySeconds": 2
  }
}
```

| Setting | Default | What it does |
|---|---|---|
| `workflowName` | *required* | The registered workflow to start |
| `version` | latest | The workflow version. The server pins it when it compiles the agent |
| `syncWaitSeconds` | `10` | How long a call waits for the workflow to end before it returns a handle. `0` always returns a handle |
| `retryCount` | `2` | Automatic retries of a failed or timed-out workflow. `0` turns them off |
| `retryDelaySeconds` | `2` | Seconds before the first automatic retry, with linear backoff |

## What the server does with the tool

When it compiles the agent, the server:

- Takes the tool's description and input schema from the workflow definition, unless the agent sets a description. The rules are the same as for the [built-in MCP server](mcp-guide.md#choose-the-tools): the description is the workflow's `description`, or `Conductor tool '<name>'` when that is empty; the input schema is the workflow's `inputSchema` of type `JSON`, or else one property for each `inputParameters` entry. The advice in [Write tools an LLM can use](mcp-guide.md#write-tools-an-llm-can-use) applies too. The workflow does not need `mcp.enabled`: the agent author names it.
- Pins the version: the one the agent gives, or the latest one. The agent keeps that version for the whole run.
- Rejects the agent before it runs if the workflow or the version does not exist.
- Adds four companion tools to the agent, once:

| Tool | Arguments | What it does |
|---|---|---|
| `get_workflow_status` | `workflowId` | Returns the status, and the output when the workflow has completed |
| `wait_for_workflow` | `workflowId`, `timeoutSeconds` (default 300, no cap) | Waits until the workflow ends or the timeout passes, then returns the same as `get_workflow_status` |
| `cancel_workflow` | `workflowId` | Terminates a running workflow |
| `retry_workflow` | `workflowId` | Runs a `FAILED`, `TIMED_OUT` or `TERMINATED` workflow again from the task that failed. Completed tasks do not run again |

An agent cannot have its own tools with these four names.

When the LLM calls the tool, the server passes the LLM's arguments as the workflow input, and nothing else. A workflow with `enforceSchema` gets only the arguments its schema describes.

## A call waits briefly, then returns a handle

A call starts the workflow and waits up to `syncWaitSeconds`:

- If the workflow completes in that time, the LLM gets the result in the same call: `{"workflowId": "<workflow-id>", "status": "COMPLETED", "output": {...}}`.
- If not, the LLM gets a handle, `{"workflowId": "<workflow-id>", "status": "RUNNING"}`, and continues.
- If the workflow fails, or does not start, the LLM gets the failure as the tool result, with `reasonForIncompletion` or `error`. The agent does not fail.

**Who decides when to wait.** The LLM decides what to do with a handle: do other work first, check the status, wait, or cancel. The server provides the means and does not plan. Only the agent knows whether its next step needs the result, so the decision stays with it. This is the same model as long-running tool calls in MCP: a short call returns its result, and a long one returns something to check later. While a wait runs, the agent's loop does not call the LLM, so waiting costs no tokens.

Set `syncWaitSeconds` to how long the workflow usually takes. A short workflow then returns its result in the same call, and the LLM does not need a second call.

The companion tools act only on workflows that the agent execution started. They return an error for any other workflow ID, so a confused or prompt-injected LLM cannot read, stop or retry unrelated workflows.

## The agent and the workflows it started end together

An agent does not end while a workflow it started still runs:

1. If the LLM gives a final answer while a started workflow runs, the agent reminds it, up to two times, to wait for the workflow or cancel it.
2. If the LLM still does not, the server waits for every started workflow after the loop ends. Each workflow's result goes into the agent output under `startedWorkflows`.

When the agent is stopped from outside, the server terminates the started workflows that still run. This covers a terminate through the UI or API, the agent's token or time limit, a guardrail failure that stops the agent, a failure of the agent, and the agent's own timeout.

Waits have no cap of their own, as for a sub-workflow. Give a long workflow its own `timeoutSeconds`, or give the agent a time limit: a call or a `wait_for_workflow` that is still waiting returns at the agent's time limit, and the next turn stops the agent.

## Failed workflows are retried from the failed task

When a started workflow fails or times out, the server retries it with the Conductor workflow retry. The retry starts from the task that failed: completed tasks do not run again, and the workflow ID stays the same. The defaults are 2 retries, 2 seconds apart with linear backoff. A terminated workflow is not retried automatically.

While retries remain, the LLM sees the workflow as `RUNNING`. When they are used up, the LLM gets the failure reason and can call `retry_workflow`. The retry starts when the agent next reads the workflow status: in a call, a companion tool, the end-of-run reminder or the wait after the loop. A failure is therefore never lost, but its retry can start later than the failure.

As for any retried task, make each step of the workflow safe to run again after a failure.

## Tokens and reporting

- LLM calls inside a started workflow, and inside its sub-workflows, count toward the agent's token limit.
- In the execution, each call and each companion call is a task with the tool name, the arguments and the result. They are not handoffs, and the started workflow's own tasks are not the agent's events.
- On the agent's SSE stream, workflow tool calls do not have `tool_call` and `tool_result` events yet. Read them from the execution.

## Next steps

- [Conductor Agents](conductor-agents.md) for the agent lifecycle.
- [MCP Integration](mcp-guide.md) to expose workflows to external MCP clients.
- [Agent Configuration](agent-configuration.md) for the other agent settings.
