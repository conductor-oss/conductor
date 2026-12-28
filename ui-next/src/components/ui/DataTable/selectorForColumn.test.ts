/**
 * The Type column in the execution task list was unsortable: clicking the
 * header did nothing while the values rendered correctly.
 *
 * DataTable resolved a column two different ways. Display went through
 * formatForColumn, which uses lodash _get and understands dot paths, while
 * sorting used plain bracket access -- so a column named "workflowTask.type"
 * looked up row["workflowTask.type"], got undefined for every row, and the
 * sort compared undefined to undefined and left the order untouched.
 *
 * These tests pin the two accessors to each other so they cannot drift again.
 */
import { describe, expect, it, vi } from "vitest";
import { formatForColumn, selectorForColumn } from "./helpers";
import { ColumnCustomType, LegacyColumn } from "./types";

const column = (overrides: Partial<LegacyColumn>): LegacyColumn =>
  ({ id: "c", name: "c", label: "C", ...overrides }) as LegacyColumn;

const taskRow = (type: string) => ({
  taskId: `id-${type}`,
  workflowTask: { type, name: `${type}-name` },
  outputData: { subWorkflowId: `sub-${type}` },
});

describe("selectorForColumn", () => {
  it("resolves a dot path, which is what the sort was failing on", () => {
    const selector = selectorForColumn(column({ name: "workflowTask.type" }));

    expect(selector(taskRow("HTTP"))).toBe("HTTP");
  });

  it("resolves a plain key exactly as bracket access did", () => {
    const row = taskRow("HTTP");
    const selector = selectorForColumn(column({ name: "taskId" }));

    expect(selector(row)).toBe(row["taskId"]);
  });

  it("sorts dot-path values instead of treating them all as equal", () => {
    // The regression itself: every selector call returned undefined, so no
    // comparison could order anything.
    const selector = selectorForColumn(column({ name: "workflowTask.type" }));
    const rows = [taskRow("SWITCH"), taskRow("HTTP"), taskRow("INLINE")];

    const sorted = [...rows].sort((a, b) =>
      String(selector(a)).localeCompare(String(selector(b))),
    );

    expect(sorted.map((row) => row.workflowTask.type)).toEqual([
      "HTTP",
      "INLINE",
      "SWITCH",
    ]);
  });

  it("returns undefined for a missing path rather than throwing", () => {
    const selector = selectorForColumn(column({ name: "outputData.nope" }));

    expect(selector({})).toBeUndefined();
    expect(selector(taskRow("HTTP"))).toBeUndefined();
  });

  it("prefers a column's own selector over the resolved path", () => {
    const custom = vi.fn(() => "custom");
    const selector = selectorForColumn(
      column({ name: "workflowTask.type", selector: custom }),
    );

    expect(selector(taskRow("HTTP"))).toBe("custom");
    expect(custom).toHaveBeenCalled();
  });

  it.each([
    ["workflowTask.type", "HTTP"],
    ["workflowTask.name", "HTTP-name"],
    ["outputData.subWorkflowId", "sub-HTTP"],
    ["taskId", "id-HTTP"],
  ])("agrees with formatForColumn on %s", (name, expected) => {
    // The invariant that was broken: sorting and display must resolve the
    // same value for the same column.
    const col = column({ name });
    const row = taskRow("HTTP");

    expect(selectorForColumn(col)(row)).toBe(expected);
    expect(formatForColumn(col)(row, 0)).toBe(expected);
  });

  it("agrees with formatForColumn on a dot path behind a renderer", () => {
    // renderer maps to format, not selector, so the Type column kept
    // displaying correctly while being unsortable.
    const col = column({
      name: "workflowTask.type",
      renderer: (value: string) => `<${value}>`,
    });
    const row = taskRow("HTTP");

    expect(selectorForColumn(col)(row)).toBe("HTTP");
    expect(formatForColumn(col)(row, 0)).toBe("<HTTP>");
  });

  it("resolves the dot path a JSON column stringifies", () => {
    const col = column({
      name: "workflowTask",
      type: ColumnCustomType.JSON,
    });
    const row = taskRow("HTTP");

    expect(selectorForColumn(col)(row)).toEqual(row.workflowTask);
    expect(formatForColumn(col)(row, 0)).toBe(JSON.stringify(row.workflowTask));
  });
});
