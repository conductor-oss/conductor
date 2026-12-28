/**
 * Executions > Task — the Queue Wait Time column printed a bare number.
 *
 * The column had no renderer at all, so react-data-table-component wrote the
 * raw field: "4812", with nothing to say it was milliseconds. The same field in
 * the task Summary panel has always gone through durationRenderer, clamp and
 * all, because the value is startTime - scheduledTime and clock skew can make
 * it slightly negative.
 *
 * The defect was a missing renderer, which no formatting test can catch, so
 * this captures the columns the page actually hands to DataTable and exercises
 * the renderer that is wired to that column.
 */
import { render } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type { LegacyColumn } from "components/ui/DataTable/types";
import ResultsTable from "./TaskResultsTable";

const captured: { columns: LegacyColumn[] } = { columns: [] };

vi.mock("components", () => ({
  DataTable: (props: { columns: LegacyColumn[] }) => {
    captured.columns = props.columns;
    return null;
  },
  NavLink: ({ children }: { children?: React.ReactNode }) => <>{children}</>,
  Paper: ({ children }: { children?: React.ReactNode }) => <>{children}</>,
  Text: ({ children }: { children?: React.ReactNode }) => <>{children}</>,
}));
vi.mock("components/ui/NoDataComponent", () => ({ default: () => null }));
vi.mock("components/ui/SnackbarMessage", () => ({
  SnackbarMessage: () => null,
}));
vi.mock("components/StatusBadge", () => ({ default: () => null }));
vi.mock("./BulkActionModule", () => ({ default: () => null }));
vi.mock("utils/hooks/usePushHistory", () => ({
  usePushHistory: () => vi.fn(),
}));

const queueWaitRenderer = () => {
  render(
    <ResultsTable
      resultObj={{ results: [], totalHits: 0 }}
      error={null}
      busy={false}
      page={1}
      rowsPerPage={15}
      setPage={vi.fn()}
      setSort={vi.fn()}
      setRowsPerPage={vi.fn()}
      refetchExecution={vi.fn()}
      filterOn={false}
      handleReset={vi.fn()}
    />,
  );
  const column = captured.columns.find((c) => c.id === "queueWaitTime");
  expect(column, "no queueWaitTime column").toBeDefined();
  expect(
    column!.renderer,
    "queueWaitTime column has no renderer",
  ).toBeDefined();
  return (value: unknown) => column!.renderer!(value, {});
};

describe("Queue Wait Time column", () => {
  it("renders the value with a unit instead of a bare number", () => {
    const render = queueWaitRenderer();

    expect(render(0)).toBe("0ms");
    expect(render(42)).toBe("42ms");
    expect(render(4812)).toBe("4812ms");
  });

  it("scales a long wait rather than printing a pile of milliseconds", () => {
    // durationRenderer's shape, which is what the Summary panel already shows
    // for this field: it carries all the way down to seconds rather than
    // stopping at two units the way the agent views' formatDuration does.
    const render = queueWaitRenderer();

    expect(render(95_000)).toBe("1m 35s");
    expect(render(5_400_000)).toBe("1h 30m 0s");
    expect(render(97_200_000)).toBe("1d 3h 0m 0s");
  });

  it("clamps the negative values clock skew produces", () => {
    // startTime - scheduledTime, so sub-millisecond skew can go under zero.
    const render = queueWaitRenderer();

    expect(render(-6)).toBe("0ms");
  });

  it("renders nothing when the field is absent", () => {
    const render = queueWaitRenderer();

    expect(render(undefined)).toBe("");
    expect(render(null)).toBe("");
  });
});
