/**
 * Where the detail panel's width is applied, not what the number is.
 *
 * agentViewLayout.test.ts already covers clampPanelFraction's arithmetic, and
 * it passed throughout a version of this view that rendered the panel at its
 * 320px min-width instead of the share it was asked for: the percentage was set
 * on the inner box, whose parent is the wrapper, and the wrapper is sized by its
 * own content — a percentage against an indefinite width resolves to auto. Only
 * measuring in a real browser caught it.
 *
 * jsdom does no layout, so this cannot assert a pixel width. What it can assert
 * is the structure that made the pixel width wrong: the percentage belongs to
 * the pane's own flex child, and the box inside it must not carry one.
 */
import { fireEvent, render, screen } from "@testing-library/react";
import { beforeAll, describe, expect, it, vi } from "vitest";
import { AgentRunView } from "./AgentRunView";
import { AgentRunData, AgentStatus } from "./types";
import {
  MIN_DIAGRAM_WIDTH,
  PANEL_DEFAULT_FRACTION,
  PANEL_MIN_WIDTH,
} from "./agentViewLayout";

vi.mock("./AgentExecutionDiagram", () => ({
  AgentExecutionDiagram: ({ onNodeSelect }: any) => (
    <button onClick={() => onNodeSelect("node-1", { kind: "agent" })}>
      Select node
    </button>
  ),
}));

vi.mock("./AgentDetailPanel", () => ({
  AgentDetailPanel: () => <div data-testid="detail-panel" />,
}));

const ZERO_TOKENS = { promptTokens: 0, completionTokens: 0, totalTokens: 0 };

const run: AgentRunData = {
  id: "root-run",
  agentName: "duration-probe",
  status: AgentStatus.COMPLETED,
  totalTokens: ZERO_TOKENS,
  totalDurationMs: 0,
  turns: [
    {
      turnNumber: 1,
      events: [],
      status: AgentStatus.COMPLETED,
      durationMs: 0,
      tokens: ZERO_TOKENS,
      subAgents: [],
    },
  ],
};

beforeAll(() => {
  Element.prototype.scrollIntoView = vi.fn();
});

/** Open the panel and hand back the box that carries the sizing. */
const openPanel = () => {
  render(<AgentRunView agentRun={run} onDrillIn={vi.fn()} isRoot />);
  fireEvent.click(screen.getByText("Select node"));

  const panel = screen.getByTestId("detail-panel");
  // panel -> inner box -> wrapper (the pane's flex child) -> pane
  const inner = panel.parentElement!;
  const wrapper = inner.parentElement!;
  return { inner, wrapper, pane: wrapper.parentElement! };
};

describe("detail panel sizing", () => {
  it("puts the width on the pane's own flex child", () => {
    const { wrapper, pane } = openPanel();

    // The wrapper must be a direct child of the two-pane row, or a percentage
    // on it resolves against the wrong box.
    expect(wrapper.parentElement).toBe(pane);
    expect(getComputedStyle(wrapper).width).toBe(
      `${PANEL_DEFAULT_FRACTION * 100}%`,
    );
  });

  it("does not put a percentage width on the box inside it", () => {
    // This is the regression: a percentage here resolves against a wrapper that
    // is sized by its content, so the panel collapsed to its min-width.
    const { inner } = openPanel();

    expect(getComputedStyle(inner).width).not.toContain("%");
  });

  it("carries the bounds the workflow view uses on its own panel", () => {
    const { wrapper } = openPanel();
    const style = getComputedStyle(wrapper);

    expect(style.minWidth).toBe(`${PANEL_MIN_WIDTH}px`);
    expect(style.maxWidth).toBe(`calc(100% - ${MIN_DIAGRAM_WIDTH}px)`);
  });

  it("leaves no panel in the pane until a node is selected", () => {
    render(<AgentRunView agentRun={run} onDrillIn={vi.fn()} isRoot />);

    expect(screen.queryByTestId("detail-panel")).toBeNull();
  });
});
