import { describe, expect, it } from "vitest";

import {
  computeMetrics,
  formatDuration,
  isFailedTaskStatus,
  mapTaskStatus,
  replaceAgentRunNode,
  taskSuccess,
  timelineItemKind,
  transformWorkflowExecutionToAgentRun,
} from "./agentExecutionUtils";
import {
  AgentRunData,
  AgentStatus,
  AgentStrategy,
  AgentTimelineKind,
  EventType,
} from "./types";

function task(overrides: Record<string, unknown>) {
  return {
    taskId: String(overrides.taskId ?? overrides.referenceTaskName),
    referenceTaskName: "task",
    taskType: "SIMPLE",
    workflowTask: {
      name: "task",
      taskReferenceName: "task",
      type: "SIMPLE",
    },
    status: "COMPLETED",
    executed: true,
    loopOverTask: false,
    ...overrides,
  } as any;
}

function execution(tasks: any[], overrides: Record<string, unknown> = {}) {
  return {
    workflowId: "execution-id",
    workflowName: "agent",
    status: "COMPLETED",
    startTime: 0,
    endTime: 100,
    executionTime: 100,
    input: { prompt: "hello" },
    output: {},
    tasks,
    workflowDefinition: { metadata: {} },
    ...overrides,
  } as any;
}

// Regression coverage for issue #4260: a FAILED_WITH_TERMINAL_ERROR task (and
// the other terminal-failure statuses) previously fell through to RUNNING,
// rendering a perpetual "running" chip + spinner for an already-failed task.

describe("formatDuration", () => {
  // The defect: it grew one unit and stopped, so every agent run past a minute
  // was reported in seconds -- "300.0s" for five minutes, "3600.0s" for an hour.
  it("carries past seconds into minutes, hours and days", () => {
    expect(formatDuration(5 * 60_000)).toBe("5m 0s");
    expect(formatDuration(60 * 60_000)).toBe("1h 0m");
    expect(formatDuration(27 * 60 * 60_000)).toBe("1d 3h");
  });

  it("leaves sub-minute output exactly as it was", () => {
    expect(formatDuration(1)).toBe("1ms");
    expect(formatDuration(840)).toBe("840ms");
    expect(formatDuration(1000)).toBe("1.0s");
    expect(formatDuration(7340)).toBe("7.3s");
    expect(formatDuration(59_999)).toBe("59.9s");
  });

  it("truncates the smaller unit rather than rounding it up", () => {
    // 1m 59.9s must not read "2m 0s" and claim time that has not passed.
    expect(formatDuration(119_900)).toBe("1m 59s");
    expect(formatDuration(3_599_999)).toBe("59m 59s");
    expect(formatDuration(86_399_999)).toBe("23h 59m");
  });

  it("switches unit exactly on the boundary", () => {
    expect(formatDuration(59_999)).toBe("59.9s");
    expect(formatDuration(60_000)).toBe("1m 0s");
    expect(formatDuration(3_600_000)).toBe("1h 0m");
    expect(formatDuration(86_400_000)).toBe("1d 0h");
  });

  it("still renders nothing measurable as a dash", () => {
    expect(formatDuration(0)).toBe("\u2014");
    expect(formatDuration(-1)).toBe("\u2014");
  });
});

describe("mapTaskStatus", () => {
  it("maps COMPLETED to COMPLETED", () => {
    expect(mapTaskStatus("COMPLETED")).toBe(AgentStatus.COMPLETED);
  });

  it.each(["FAILED", "FAILED_WITH_TERMINAL_ERROR", "TIMED_OUT", "CANCELED"])(
    "maps terminal-failure status %s to FAILED",
    (status) => {
      expect(mapTaskStatus(status)).toBe(AgentStatus.FAILED);
    },
  );

  it.each(["IN_PROGRESS", "SCHEDULED", "PENDING"])(
    "maps in-progress status %s to RUNNING",
    (status) => {
      expect(mapTaskStatus(status)).toBe(AgentStatus.RUNNING);
    },
  );

  it("does not fall through to RUNNING for unknown/other terminal statuses", () => {
    expect(mapTaskStatus("SKIPPED")).toBe(AgentStatus.FAILED);
    expect(mapTaskStatus("COMPLETED_WITH_ERRORS")).toBe(AgentStatus.FAILED);
    expect(mapTaskStatus("SOME_FUTURE_STATUS")).toBe(AgentStatus.FAILED);
  });
});

describe("taskSuccess", () => {
  it("returns true for COMPLETED", () => {
    expect(taskSuccess("COMPLETED")).toBe(true);
  });

  it.each(["FAILED", "FAILED_WITH_TERMINAL_ERROR", "TIMED_OUT", "CANCELED"])(
    "returns false for terminal-failure status %s",
    (status) => {
      expect(taskSuccess(status)).toBe(false);
    },
  );

  it.each(["IN_PROGRESS", "SCHEDULED", "PENDING"])(
    "returns undefined (spinner) for in-progress status %s",
    (status) => {
      expect(taskSuccess(status)).toBeUndefined();
    },
  );

  it("never returns undefined (perpetual spinner) for a terminal status", () => {
    expect(taskSuccess("SKIPPED")).toBe(false);
    expect(taskSuccess("COMPLETED_WITH_ERRORS")).toBe(false);
    expect(taskSuccess("NULL")).toBe(false);
  });
});

describe("isFailedTaskStatus", () => {
  it.each(["FAILED", "FAILED_WITH_TERMINAL_ERROR", "TIMED_OUT", "CANCELED"])(
    "treats %s as a terminal failure",
    (status) => {
      expect(isFailedTaskStatus(status)).toBe(true);
    },
  );

  it.each(["COMPLETED", "IN_PROGRESS", "SCHEDULED", "SKIPPED"])(
    "does not treat %s as a terminal failure",
    (status) => {
      expect(isFailedTaskStatus(status)).toBe(false);
    },
  );
});

describe("transformWorkflowExecutionToAgentRun timeline", () => {
  it("uses the server-provided aggregate token usage", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution(
        [
          task({
            referenceTaskName: "root_llm",
            taskType: "LLM_CHAT_COMPLETE",
            inputData: { model: "gpt", messages: [] },
            outputData: { promptTokens: 10, completionTokens: 2 },
          }),
        ],
        {
          aggregateTokenUsage: {
            promptTokens: 60,
            completionTokens: 12,
            totalTokens: 72,
          },
        },
      ),
    );

    expect(run.totalTokens).toEqual({
      promptTokens: 60,
      completionTokens: 12,
      totalTokens: 72,
    });
  });

  it("preserves structured execution input, output, and runtime type for inspection", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([], {
        input: { prompt: "hello", context: { customerId: "c-1" } },
        output: { answer: "done", sources: ["kb"] },
        workflowDefinition: {
          metadata: {
            agent_sdk: "conductor",
            agentDef: { name: "support_agent", strategy: "handoff" },
          },
        },
      }),
    );

    expect(run.agentType).toBe("conductor");
    expect(run.input).toEqual({
      prompt: "hello",
      context: { customerId: "c-1" },
    });
    expect(run.output).toEqual({ answer: "done", sources: ["kb"] });
  });

  it("places MCP discovery before loop turns instead of appending it last", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        task({
          referenceTaskName: "agent_list_mcp_0",
          taskType: "LIST_MCP_TOOLS",
          seq: "1",
          startTime: 10,
          endTime: 12,
        }),
        task({
          referenceTaskName: "agent_mcp_filter_llm",
          taskType: "LLM_CHAT_COMPLETE",
          seq: "2",
          startTime: 15,
          endTime: 20,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "STOP", result: "filtered" },
        }),
        task({
          referenceTaskName: "agent_loop",
          taskType: "DO_WHILE",
          loopOverTask: true,
          seq: "3",
          startTime: 25,
          endTime: 80,
        }),
        task({
          referenceTaskName: "agent_llm__1",
          taskType: "LLM_CHAT_COMPLETE",
          loopOverTask: true,
          seq: "4",
          startTime: 30,
          endTime: 40,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "TOOL_CALLS" },
        }),
        task({
          referenceTaskName: "agent_llm__2",
          taskType: "LLM_CHAT_COMPLETE",
          loopOverTask: true,
          seq: "5",
          startTime: 50,
          endTime: 60,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "STOP", result: "answer" },
        }),
      ]),
    );

    expect(run.turns.map(timelineItemKind)).toEqual([
      AgentTimelineKind.PREPARATION,
      AgentTimelineKind.TURN,
      AgentTimelineKind.TURN,
    ]);
    expect(run.turns.map((turn) => turn.turnNumber)).toEqual([0, 1, 2]);
  });

  it("keeps forked prefill tools in preparation and preserves their fork group", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        task({
          referenceTaskName: "agent_prefill_fork",
          taskType: "FORK_JOIN",
          seq: "1",
          startTime: 10,
          endTime: 10,
        }),
        task({
          referenceTaskName: "agent_prefill_0",
          taskType: "SIMPLE",
          seq: "2",
          startTime: 11,
          endTime: 13,
        }),
        task({
          referenceTaskName: "agent_prefill_1",
          taskType: "SIMPLE",
          seq: "3",
          startTime: 12,
          endTime: 14,
        }),
        task({
          referenceTaskName: "agent_prefill_join",
          taskType: "JOIN",
          seq: "4",
          startTime: 11,
          endTime: 15,
        }),
        task({
          referenceTaskName: "agent_llm",
          taskType: "LLM_CHAT_COMPLETE",
          seq: "5",
          startTime: 20,
          endTime: 30,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "STOP", result: "answer" },
        }),
      ]),
    );

    expect(run.turns.map(timelineItemKind)).toEqual([
      AgentTimelineKind.PREPARATION,
      AgentTimelineKind.TURN,
    ]);
    expect(run.turns[0].events).toHaveLength(2);
    expect(run.turns[0].events.map((event) => event.parallelGroup)).toEqual([
      "agent_prefill_fork",
      "agent_prefill_fork",
    ]);
  });

  it("keeps sequential discovery calls separate from forked tool calls", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        task({
          referenceTaskName: "agent_list_mcp_0",
          taskType: "LIST_MCP_TOOLS",
          seq: "1",
        }),
        task({
          referenceTaskName: "agent_list_mcp_1",
          taskType: "LIST_MCP_TOOLS",
          seq: "2",
        }),
      ]),
    );

    const discoveryCalls = run.turns[0].events.filter(
      (event) => event.type === "TOOL_CALL",
    );
    expect(discoveryCalls).toHaveLength(2);
    expect(
      discoveryCalls.every((event) => event.parallelGroup === undefined),
    ).toBe(true);
  });

  it("renders root work after a loop as finalization", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        task({
          referenceTaskName: "agent_llm__1",
          taskType: "LLM_CHAT_COMPLETE",
          loopOverTask: true,
          seq: "1",
          startTime: 20,
          endTime: 30,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "STOP", result: "turn answer" },
        }),
        task({
          referenceTaskName: "agent_final",
          taskType: "LLM_CHAT_COMPLETE",
          seq: "2",
          startTime: 40,
          endTime: 50,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "STOP", result: "final answer" },
        }),
      ]),
    );

    expect(run.turns.map(timelineItemKind)).toEqual([
      AgentTimelineKind.TURN,
      AgentTimelineKind.FINALIZATION,
    ]);
  });

  it("preserves every LLM message for inspection", () => {
    const messages = [
      { role: "system", message: "Coordinator instructions" },
      { role: "system", message: "Injected recall instructions" },
      { role: "user", message: "Investigate the timeout" },
    ];
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        task({
          referenceTaskName: "agent_loop",
          taskType: "DO_WHILE",
          loopOverTask: true,
        }),
        task({
          referenceTaskName: "agent_llm__1",
          taskType: "LLM_CHAT_COMPLETE",
          loopOverTask: true,
          inputData: { model: "gpt", messages },
          outputData: { finishReason: "STOP", result: "answer" },
        }),
      ]),
    );

    const thinking = run.turns[0].events.find(
      (event) => event.type === EventType.THINKING,
    );
    expect((thinking?.detail as any).prompt.messages).toEqual(messages);
    // `input` stays the concise payload the Input tab and event rows render.
    expect((thinking?.detail as any).input).toEqual({
      instructions: "Coordinator instructions",
      message: "Investigate the timeout",
    });
  });

  it("preserves every LLM message for a root-level call", () => {
    const messages = [
      { role: "system", message: "Coordinator instructions" },
      { role: "system", message: "Injected recall instructions" },
      { role: "user", message: "Summarize the incident" },
    ];
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        task({
          referenceTaskName: "agent_llm",
          taskType: "LLM_CHAT_COMPLETE",
          inputData: { model: "gpt", messages },
          outputData: { finishReason: "STOP", result: "answer" },
        }),
      ]),
    );

    const thinking = run.turns
      .flatMap((turn) => turn.events)
      .find((event) => event.type === EventType.THINKING);
    expect((thinking?.detail as any).prompt.messages).toEqual(messages);
    expect((thinking?.detail as any).input).toEqual({
      instructions: "Coordinator instructions",
      message: "Summarize the incident",
    });
  });

  it("excludes preparation and finalization from agent-turn metrics", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        task({
          referenceTaskName: "agent_list_mcp_0",
          taskType: "LIST_MCP_TOOLS",
          seq: "1",
          startTime: 10,
          endTime: 11,
        }),
        task({
          referenceTaskName: "agent_llm__1",
          taskType: "LLM_CHAT_COMPLETE",
          loopOverTask: true,
          seq: "2",
          startTime: 20,
          endTime: 30,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "STOP", result: "turn answer" },
        }),
        task({
          referenceTaskName: "agent_final",
          taskType: "LLM_CHAT_COMPLETE",
          seq: "3",
          startTime: 40,
          endTime: 50,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "STOP", result: "final answer" },
        }),
      ]),
    );

    expect(computeMetrics(run).totalTurns).toBe(1);
  });

  // Regression coverage for issue #1454: sub-agent nodes were labelled with the
  // PARENT's invocation strategy instead of their own defined strategy — a
  // router-strategy sub-agent rendered as "handoff" (whatever spawned it)
  // instead of "router" (how it orchestrates its own children).
  it("gives each sub-agent its own defined strategy, not the parent's", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution(
        [
          task({
            referenceTaskName: "researcher__1",
            taskType: "SUB_WORKFLOW",
            outputData: { subWorkflowId: "wf-researcher", result: "done" },
          }),
        ],
        {
          workflowDefinition: {
            metadata: {
              agentDef: {
                name: "agent",
                strategy: "handoff",
                agents: [
                  {
                    name: "researcher",
                    strategy: "router",
                    agents: [{ name: "web_search" }, { name: "arxiv" }],
                  },
                ],
              },
            },
          },
        },
      ),
    );

    const researcher = run.turns
      .flatMap((turn) => turn.subAgents)
      .find((sub) => sub.agentName === "researcher");

    expect(researcher?.strategy).toBe(AgentStrategy.ROUTER);
    // Regression coverage for issue #1452: the Execution diagram needs this
    // count to know a collapsed sub-agent has its own children worth
    // expanding, even before that sub-agent's own execution has been fetched.
    expect(researcher?.subAgentCount).toBe(2);
  });

  it("shows no strategy for a leaf sub-agent (no nested agents of its own)", () => {
    // Task runs inside a DO_WHILE iteration so it goes through the
    // handoff/loop sub-agent path, which used to hardcode strategy=SINGLE
    // for every sub-agent regardless of its own definition.
    const run = transformWorkflowExecutionToAgentRun(
      execution(
        [
          task({
            referenceTaskName: "writer__1",
            taskType: "SUB_WORKFLOW",
            loopOverTask: true,
            outputData: { subWorkflowId: "wf-writer", result: "done" },
          }),
        ],
        {
          workflowDefinition: {
            metadata: {
              agentDef: {
                name: "agent",
                strategy: "handoff",
                agents: [{ name: "writer", strategy: "single" }],
              },
            },
          },
        },
      ),
    );

    const writer = run.turns
      .flatMap((turn) => turn.subAgents)
      .find((sub) => sub.agentName === "writer");

    expect(writer?.strategy).toBeUndefined();
    expect(writer?.subAgentCount).toBeUndefined();
  });

  it("derives the root agent's own strategy from its definition, not the runtime shape", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution(
        [
          task({
            referenceTaskName: "researcher__1",
            taskType: "SUB_WORKFLOW",
            outputData: { subWorkflowId: "wf-researcher", result: "done" },
          }),
        ],
        {
          workflowName: "agent",
          workflowDefinition: {
            metadata: {
              agentDef: {
                name: "agent",
                strategy: "router",
                agents: [{ name: "researcher" }],
              },
            },
          },
        },
      ),
    );

    expect(run.strategy).toBe(AgentStrategy.ROUTER);
  });
});

// Regression coverage for issue #1452: the Execution diagram only ever
// rendered one level of a sub-agent tree because the underlying AgentRunData
// for a sub-agent was a shallow stub — its own execution was never fetched
// unless the user fully navigated away via "drill in". replaceAgentRunNode
// is the pure tree-update primitive that splices a freshly-fetched
// sub-agent's real turns/subAgents into the existing tree in place, which is
// what makes lazy expand-in-place possible.
describe("replaceAgentRunNode", () => {
  function leaf(id: string): AgentRunData {
    return {
      id,
      agentName: id,
      turns: [],
      status: AgentStatus.COMPLETED,
      totalTokens: { promptTokens: 0, completionTokens: 0, totalTokens: 0 },
      totalDurationMs: 0,
    };
  }

  function withChild(root: AgentRunData, child: AgentRunData): AgentRunData {
    return {
      ...root,
      turns: [
        {
          turnNumber: 1,
          status: AgentStatus.COMPLETED,
          durationMs: 0,
          tokens: { promptTokens: 0, completionTokens: 0, totalTokens: 0 },
          subAgents: [child],
          events: [],
        },
      ],
    };
  }

  it("replaces a top-level sub-agent with the updater's result", () => {
    const root = withChild(leaf("root"), leaf("child"));

    const updated = replaceAgentRunNode(root, "child", (node) => ({
      ...node,
      expanded: true,
      turns: [
        {
          turnNumber: 1,
          status: AgentStatus.COMPLETED,
          durationMs: 0,
          tokens: { promptTokens: 0, completionTokens: 0, totalTokens: 0 },
          subAgents: [leaf("grandchild")],
          events: [],
        },
      ],
    }));

    const updatedChild = updated.turns[0].subAgents[0];
    expect(updatedChild.expanded).toBe(true);
    expect(updatedChild.turns[0].subAgents[0].id).toBe("grandchild");
  });

  it("finds and replaces a deeply nested sub-agent, several levels down", () => {
    const grandchild = leaf("grandchild");
    const child = withChild(leaf("child"), grandchild);
    const root = withChild(leaf("root"), child);

    const updated = replaceAgentRunNode(root, "grandchild", (node) => ({
      ...node,
      expanded: true,
    }));

    const updatedGrandchild =
      updated.turns[0].subAgents[0].turns[0].subAgents[0];
    expect(updatedGrandchild.expanded).toBe(true);
  });

  it("replaces the root itself when targetId matches the root's own id", () => {
    const root = leaf("root");
    const updated = replaceAgentRunNode(root, "root", (node) => ({
      ...node,
      expanded: true,
    }));
    expect(updated.expanded).toBe(true);
  });

  it("returns the same reference untouched when targetId isn't found", () => {
    const root = withChild(leaf("root"), leaf("child"));
    const updated = replaceAgentRunNode(root, "nonexistent", (node) => ({
      ...node,
      expanded: true,
    }));
    expect(updated).toBe(root);
  });

  it("leaves sibling branches referentially unchanged (no unnecessary re-renders)", () => {
    const untouchedSibling = leaf("sibling");
    const root: AgentRunData = {
      ...leaf("root"),
      turns: [
        {
          turnNumber: 1,
          status: AgentStatus.COMPLETED,
          durationMs: 0,
          tokens: { promptTokens: 0, completionTokens: 0, totalTokens: 0 },
          subAgents: [leaf("target"), untouchedSibling],
          events: [],
        },
      ],
    };

    const updated = replaceAgentRunNode(root, "target", (node) => ({
      ...node,
      expanded: true,
    }));

    expect(updated.turns[0].subAgents[1]).toBe(untouchedSibling);
  });
});

// A task guardrail's detector COMPLETES even when it blocks the call: the task status says the
// detector ran, the `verdicts[]` in its output say what it found. Reading only the status showed
// a guardrail that blocked the agent as "passed" — the one direction that must never be wrong.
describe("task-guardrail verdicts drive the pass/fail event", () => {
  const detector = (
    outputData: Record<string, unknown>,
    status = "COMPLETED",
  ) =>
    task({
      referenceTaskName: "_guardrail_grb_115fd84fcd77dff55af1a45c_0",
      taskType: "examples_guardrail_worker",
      status,
      seq: "2",
      startTime: 10,
      endTime: 12,
      inputData: { guardrailContext: { stampId: "grs_1" } },
      outputData,
    });

  const guardrailEvent = (detectorTask: any) => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        task({
          referenceTaskName: "agent_llm",
          taskType: "LLM_CHAT_COMPLETE",
          seq: "1",
          startTime: 0,
          endTime: 5,
          inputData: { model: "gpt", messages: [] },
          outputData: { finishReason: "STOP", result: "answer" },
        }),
        detectorTask,
      ]),
    );
    return run.turns
      .flatMap((turn) => turn.events)
      .find((event) => event.id.endsWith("-guardrail"));
  };

  it("reports a failing verdict as GUARDRAIL_FAIL even though the task completed", () => {
    const event = guardrailEvent(
      detector({
        verdicts: [
          {
            itemId: "item-0",
            passed: false,
            reason: "contains a banned word",
            detections: [{ type: "FORBIDDEN", start: 8, end: 17 }],
          },
        ],
        detectorVersion: "examples-worker-v1",
      }),
    );

    expect(event?.type).toBe(EventType.GUARDRAIL_FAIL);
    expect(event?.success).toBe(false);
    expect(event?.summary).toContain("contains a banned word");
  });

  it("reports a passing verdict as GUARDRAIL_PASS", () => {
    const event = guardrailEvent(
      detector({ verdicts: [{ itemId: "item-0", passed: true }] }),
    );

    expect(event?.type).toBe(EventType.GUARDRAIL_PASS);
    expect(event?.success).toBe(true);
  });

  it("still fails when the detector task itself failed", () => {
    const event = guardrailEvent(detector({}, "FAILED"));

    expect(event?.type).toBe(EventType.GUARDRAIL_FAIL);
  });
});

// A guardrail with a builtin detector runs inside the LLM worker and schedules no task, so there
// is nothing in the DAG to recognise. Its only trace is the evidence on the task it guarded.
describe("in-process guardrails surface from task evidence", () => {
  const guarded = (evaluations: unknown[]) =>
    task({
      referenceTaskName: "sdk_demo_agent_llm",
      taskType: "LLM_CHAT_COMPLETE",
      status: "FAILED_WITH_TERMINAL_ERROR",
      seq: "1",
      startTime: 0,
      endTime: 5,
      inputData: { model: "gpt-4o", messages: [] },
      outputData: {},
      executionMetadata: { additionalContext: { guardrails: { evaluations } } },
    });

  const events = (detectorTask: any) =>
    transformWorkflowExecutionToAgentRun(execution([detectorTask]))
      .turns.flatMap((turn) => turn.events)
      .filter((event) => event.id.includes("guardrail-evidence"));

  it("renders a blocked in-process guardrail with no detector task present", () => {
    const [event] = events(
      guarded([
        {
          guardrail: "prompt-injection",
          point: "USER_MESSAGE",
          outcome: "BLOCKED",
          latencyMillis: 1200,
        },
      ]),
    );

    expect(event?.type).toBe(EventType.GUARDRAIL_FAIL);
    expect(event?.success).toBe(false);
    expect(event?.summary).toContain("prompt-injection");
    expect(event?.summary).toContain("USER_MESSAGE");
  });

  it("renders a passing evaluation as a pass", () => {
    const [event] = events(
      guarded([{ guardrail: "pii", point: "MODEL_OUTPUT", outcome: "PASSED" }]),
    );

    expect(event?.type).toBe(EventType.GUARDRAIL_PASS);
    expect(event?.success).toBe(true);
  });

  it("does not call a redaction a pass — the guardrail did act", () => {
    const [event] = events(
      guarded([{ guardrail: "pii", point: "PROMPT", outcome: "REDACTED" }]),
    );

    expect(event?.type).toBe(EventType.GUARDRAIL_FAIL);
    expect(event?.summary).toContain("redacted");
  });

  it("emits one event per evaluation", () => {
    expect(
      events(
        guarded([
          { guardrail: "pii", point: "PROMPT", outcome: "PASSED" },
          { guardrail: "pii", point: "MODEL_OUTPUT", outcome: "REDACTED" },
        ]),
      ),
    ).toHaveLength(2);
  });

  it("adds nothing when a task carries no guardrail evidence", () => {
    expect(
      events(
        task({
          referenceTaskName: "plain_llm",
          taskType: "LLM_CHAT_COMPLETE",
          seq: "1",
          inputData: { model: "gpt-4o", messages: [] },
          outputData: {},
        }),
      ),
    ).toHaveLength(0);
  });
});

describe("decision tasks", () => {
  it.each([false, true])(
    "keeps Decision inference out of tools (loop: %s)",
    (loopOverTask) => {
      const output = {
        model: "jev-1.13",
        answers: { action: { type: "choice", choice: "a", confidence: 0.9 } },
        usage: { inputTokens: 12, outputTokens: 2, cost: 0.001 },
        latencyMs: 25,
        requestId: "request",
      };
      const run = transformWorkflowExecutionToAgentRun(
        execution(
          [
            task({
              taskId: "decision",
              referenceTaskName: loopOverTask ? "decide__1" : "decide",
              loopOverTask,
              taskType: "SWITCH",
              inputData: {
                _conductorDeferredEvaluator: true,
                provider: "decision",
                model: "jev-1.13",
                state: "state",
                questions: { action: {} },
              },
              outputData: output,
            }),
          ],
          {
            workflowDefinition: {
              metadata: {
                classifier: "agent",
                agentDef: { model: "jev-1.13" },
              },
            },
          },
        ),
      );
      const event = run.turns
        .flatMap((t) => t.events)
        .find((e) => e.type === EventType.DECISION);
      expect(run.agentType).toBeUndefined();
      expect(event?.tokens?.totalTokens).toBe(14);
      expect(
        run.turns.reduce((sum, turn) => sum + turn.tokens.totalTokens, 0),
      ).toBe(14);
      expect(event?.detail).toMatchObject({ output });
      expect(event?.success).toBe(true);
      expect(
        run.turns
          .flatMap((turn) => turn.events)
          .filter((event) => event.type === EventType.TOOL_CALL),
      ).toHaveLength(0);
    },
  );
});

it.each([
  { decision: false, childName: "billing" },
  { decision: true, childName: "billing" },
  { decision: false, childName: "router" },
])(
  "renders router inference before child '$childName' (Decision=$decision)",
  ({ decision, childName }) => {
    const selectorResult = decision
      ? {
          model: "jev-1.13",
          answers: { agent: { type: "choice", choice: childName } },
          usage: { inputTokens: 10, outputTokens: 2 },
        }
      : childName;
    const selector = task({
      taskId: "selector",
      taskType: decision ? "SWITCH" : "SUB_WORKFLOW",
      referenceTaskName: decision ? "triage_router" : "triage_router__1",
      loopOverTask: !decision,
      startTime: 10,
      endTime: 20,
      inputData: decision
        ? {
            _conductorDeferredEvaluator: true,
            model: "jev-1.13",
            state: "route this",
            questions: { agent: {} },
          }
        : {
            subWorkflowName: "triage_selector",
            subWorkflowDefinition: {
              metadata: {
                agentDef: {
                  name: "triage_selector",
                  kind: "chat",
                  model: "openai/gpt-6-luna",
                },
              },
            },
          },
      outputData: decision
        ? selectorResult
        : { subWorkflowId: "selector-run", result: selectorResult },
    });
    const selected = task({
      taskId: childName,
      taskType: "SUB_WORKFLOW",
      referenceTaskName: decision
        ? "triage_selected_0"
        : `triage_handoff_0_${childName}__1`,
      loopOverTask: !decision,
      startTime: 20,
      endTime: 40,
      inputData: {
        subWorkflowName: childName,
        subWorkflowDefinition: {
          metadata: {
            agentDef: {
              name: childName,
              kind: "chat",
              model: "openai/gpt-6-luna",
            },
          },
        },
      },
      outputData: { subWorkflowId: "billing-run", result: "handled" },
    });
    const run = transformWorkflowExecutionToAgentRun(
      execution([selector, selected], {
        workflowName: "triage",
        workflowDefinition: {
          metadata: {
            agentDef: {
              name: "triage",
              strategy: "router",
              agents: [{ name: childName, kind: "chat" }],
            },
          },
        },
      }),
    );
    expect(run.turns).toHaveLength(2);
    expect(run.turns[0].subAgents).toEqual([]);
    expect(run.turns[0].events[0]).toMatchObject({
      type: decision ? EventType.DECISION : EventType.THINKING,
      targetAgent: childName,
    });
    expect(run.turns[1].subAgents.map((sub) => sub.agentName)).toEqual([
      childName,
    ]);
    expect(run.turns[1].strategy).toBe(AgentStrategy.SEQUENTIAL);
  },
);

describe("workflow tool calls", () => {
  const loopTask = (overrides: Record<string, unknown>) =>
    task({
      loopOverTask: true,
      seq: "1",
      startTime: 10,
      endTime: 20,
      ...overrides,
    });
  const llm = loopTask({
    referenceTaskName: "agent_llm__1",
    taskType: "LLM_CHAT_COMPLETE",
    inputData: { model: "gpt", messages: [] },
    outputData: { finishReason: "TOOL_CALLS", result: "" },
  });
  const toolEvents = (run: AgentRunData) =>
    run.turns
      .flatMap((turn) => turn.events)
      .filter((e) => e.type === EventType.TOOL_CALL);

  it("names a workflow tool call by the tool the LLM called and links its workflow", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        llm,
        loopTask({
          referenceTaskName: "call_1__1",
          taskType: "AGENT_WORKFLOW_TOOL",
          inputData: {
            _agent_tool_name: "start_server",
            workflowName: "wt_slow",
          },
          outputData: { workflowId: "wf-1", status: "RUNNING" },
        }),
      ]),
    );

    const [call] = toolEvents(run);
    expect(call.toolName).toBe("start_server");
    expect(call.startedWorkflowId).toBe("wf-1");
  });

  it("hides the end checks that passed and the end wait", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        llm,
        loopTask({
          referenceTaskName: "agent_workflow_end_check__1",
          taskType: "AGENT_WORKFLOW_END_CHECK",
          outputData: { passed: true },
        }),
        task({
          referenceTaskName: "agent_workflow_end_wait",
          taskType: "AGENT_WORKFLOW_END_WAIT",
          seq: "2",
          startTime: 30,
          endTime: 40,
          outputData: { startedWorkflows: [] },
        }),
      ]),
    );

    expect(toolEvents(run)).toEqual([]);
    expect(run.turns.map(timelineItemKind)).toEqual([AgentTimelineKind.TURN]);
  });

  it("shows an end check that reminded the LLM to wait", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        llm,
        loopTask({
          referenceTaskName: "agent_workflow_end_check__1",
          taskType: "AGENT_WORKFLOW_END_CHECK",
          outputData: { passed: false, message: "wf-1 is still running" },
        }),
      ]),
    );

    expect(toolEvents(run).map((e) => e.toolName)).toEqual([
      "AGENT_WORKFLOW_END_CHECK",
    ]);
  });

  it("keeps the task type as the name of a tool without a tool name", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        llm,
        loopTask({
          referenceTaskName: "lookup__1",
          taskType: "lookup",
          outputData: { ok: true },
        }),
      ]),
    );

    const [call] = toolEvents(run);
    expect(call.toolName).toBe("lookup");
    expect(call.startedWorkflowId).toBeUndefined();
  });
});

describe("token checks", () => {
  const llm = task({
    referenceTaskName: "agent_llm__1",
    taskType: "LLM_CHAT_COMPLETE",
    loopOverTask: true,
    seq: "1",
    startTime: 10,
    endTime: 20,
    inputData: { model: "gpt", messages: [] },
    outputData: { finishReason: "STOP", result: "answer" },
  });
  const tokenCheck = (overrides: Record<string, unknown>) =>
    task({
      taskType: "AGENT_TOKEN_CHECK",
      startTime: 20,
      endTime: 21,
      ...overrides,
    });
  const toolEvents = (run: AgentRunData) =>
    run.turns
      .flatMap((turn) => turn.events)
      .filter((e) => e.type === EventType.TOOL_CALL);

  it("hides the token checks that did not stop the agent", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        llm,
        tokenCheck({
          referenceTaskName: "agent_loop_token_stop_when__1",
          loopOverTask: true,
          seq: "1",
          outputData: {
            token_usage: { total_tokens: 300 },
            elapsed_seconds: 2,
            stop: false,
          },
        }),
        tokenCheck({
          referenceTaskName: "agent_token_stop_when",
          seq: "2",
          startTime: 30,
          endTime: 31,
          outputData: {
            token_usage: { total_tokens: 300 },
            elapsed_seconds: 3,
            stop: false,
          },
        }),
      ]),
    );

    expect(toolEvents(run)).toEqual([]);
    expect(run.turns.map(timelineItemKind)).toEqual([AgentTimelineKind.TURN]);
  });

  it("shows the token check that stopped the agent", () => {
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        llm,
        tokenCheck({
          referenceTaskName: "agent_loop_token_stop_when__1",
          loopOverTask: true,
          seq: "1",
          outputData: {
            token_usage: { total_tokens: 5000 },
            elapsed_seconds: 2,
            stop: true,
          },
        }),
      ]),
    );

    expect(toolEvents(run).map((e) => e.toolName)).toEqual([
      "AGENT_TOKEN_CHECK",
    ]);
  });

  it("shows a stop once, with its reason, when the check after the loop repeats it", () => {
    const stopped = {
      token_usage: { total_tokens: 304 },
      elapsed_seconds: 2,
      stop: true,
      reason: "Total tokens (304) >= limit (100)",
    };
    const run = transformWorkflowExecutionToAgentRun(
      execution([
        llm,
        tokenCheck({
          referenceTaskName: "agent_loop_token_stop_when__1",
          loopOverTask: true,
          seq: "1",
          outputData: stopped,
        }),
        tokenCheck({
          referenceTaskName: "agent_token_stop_when",
          seq: "2",
          startTime: 30,
          endTime: 31,
          outputData: stopped,
        }),
      ]),
    );

    expect(toolEvents(run).map((e) => e.summary)).toEqual([
      "AGENT_TOKEN_CHECK → Stopped: Total tokens (304) >= limit (100)",
    ]);
    expect(run.turns.map(timelineItemKind)).toEqual([AgentTimelineKind.TURN]);
  });
});
