/**
 * The Duration metric is the most-read number in the agent views, and it is the
 * one formatDuration used to get wrong: the function grew a single unit and
 * stopped, so a five-minute run was reported as "300.0s" and an hour as
 * "3600.0s".
 *
 * agentExecutionUtils.test.ts covers the arithmetic. This covers the wiring --
 * that the header really does put formatDuration's output on screen -- because
 * the fix is only visible to a user through this component, and a real agent run
 * over a minute needs an LLM key the dev cluster does not have.
 */
import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { AgentExecutionHeader } from "./AgentExecutionHeader";
import { AgentRunData, AgentStatus, ExecutionMetrics } from "./types";

const NO_TOKENS = { promptTokens: 0, completionTokens: 0, totalTokens: 0 };

const renderWithDuration = (totalDurationMs: number) => {
  const metrics: ExecutionMetrics = {
    totalAgents: 1,
    totalTurns: 1,
    totalTokens: NO_TOKENS,
    totalDurationMs,
    failedAgents: 0,
    waitingAgents: 0,
  };
  const rootRun: AgentRunData = {
    id: "run-1",
    agentName: "duration-probe",
    turns: [],
    status: AgentStatus.COMPLETED,
    totalTokens: NO_TOKENS,
    totalDurationMs,
  };
  const { unmount } = render(
    <AgentExecutionHeader metrics={metrics} rootRun={rootRun} />,
  );
  const label = screen.getByText("Duration");
  // The value is the sibling line under the label inside the same Metric box.
  const value = label.parentElement?.textContent?.replace("Duration", "") ?? "";
  unmount();
  return value.trim();
};

describe("AgentExecutionHeader duration", () => {
  it("shows minutes, hours and days instead of a pile of seconds", () => {
    expect(renderWithDuration(95_000)).toBe("1m 35s");
    expect(renderWithDuration(5 * 60_000)).toBe("5m 0s");
    expect(renderWithDuration(90 * 60_000)).toBe("1h 30m");
    expect(renderWithDuration(27 * 60 * 60_000)).toBe("1d 3h");
  });

  it("still shows a short run the way it always did", () => {
    // The two real runs on the dev cluster render here, unchanged by the fix.
    expect(renderWithDuration(15_300)).toBe("15.3s");
    expect(renderWithDuration(840)).toBe("840ms");
  });

  it("does not round a run up into a minute it never reached", () => {
    expect(renderWithDuration(59_999)).toBe("59.9s");
    expect(renderWithDuration(60_000)).toBe("1m 0s");
  });
});
