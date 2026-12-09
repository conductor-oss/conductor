/**
 * react-data-table-component sorts with raw < and >, i.e. UTF-16 code-unit
 * order: digits, then A-Z, then "_", then a-z. Three consequences, all
 * covered here:
 *
 *   - "Order_Processing" and "orderProcessing" sorted rows apart
 *   - "task_10" sorted before "task_2"
 *   - undefined was neither < nor > anything, so the comparator returned 0 and
 *     nullable columns such as outputData.subWorkflowId never sorted at all
 */
import { describe, expect, it } from "vitest";
import { compareValues, sortRows } from "./helpers";
import type { Selector, SortFunction } from "react-data-table-component";

type Row = { value?: string | number | boolean | null };

const value = ((row: Row) => row.value) as Selector<Row>;
const sorted = (
  values: (string | number | boolean | null | undefined)[],
  direction: "asc" | "desc" = "asc",
) =>
  (sortRows as SortFunction<Row>)(
    values.map((v) => ({ value: v })) as Row[],
    value,
    direction as never,
  ).map((row) => row.value);

describe("sortRows", () => {
  it("keeps differently-cased names together", () => {
    // "aaaa" has to land above both; code-unit order pushed it below them,
    // because every capital outranks every lowercase letter.
    expect(
      sorted(["orderProcessing", "aaaa", "Order_Processing", "zeta_flow"]),
    ).toEqual(["aaaa", "Order_Processing", "orderProcessing", "zeta_flow"]);
  });

  it("no longer strands lowercase names below every capitalised one", () => {
    expect(sorted(["Send_Email", "aaaa", "Alpha_flow"])).toEqual([
      "aaaa",
      "Alpha_flow",
      "Send_Email",
    ]);
  });

  it("reads digit runs as numbers", () => {
    expect(sorted(["task_10", "task_2", "task_1"])).toEqual([
      "task_1",
      "task_2",
      "task_10",
    ]);
  });

  it("actually orders a column that has empty cells", () => {
    // The real defect: undefined compared equal to everything, so the
    // populated ids kept whatever order the API returned.
    expect(
      sorted(["wf-9c2", undefined, "wf-1a7", undefined, "wf-4b0"]),
    ).toEqual(["wf-1a7", "wf-4b0", "wf-9c2", undefined, undefined]);
  });

  it("keeps empty cells last when descending too", () => {
    const result = sorted(["wf-9c2", undefined, "wf-1a7", null, ""], "desc");

    expect(result.slice(0, 2)).toEqual(["wf-9c2", "wf-1a7"]);
    expect(result.slice(2)).toHaveLength(3);
    expect(
      result.slice(2).every((v) => v === undefined || v === null || v === ""),
    ).toBe(true);
  });

  it("reverses the populated values when descending", () => {
    expect(sorted(["task_1", "task_10", "task_2"], "desc")).toEqual([
      "task_10",
      "task_2",
      "task_1",
    ]);
  });

  it("leaves an all-uppercase enum column unchanged", () => {
    // Task types have no case to fold and no digits, so the fix is a no-op
    // for the column that surfaced the wider problem.
    const types = ["SWITCH", "FORK_JOIN_DYNAMIC", "HTTP", "LLM_CHAT_COMPLETE"];

    expect(sorted(types)).toEqual([
      "FORK_JOIN_DYNAMIC",
      "HTTP",
      "LLM_CHAT_COMPLETE",
      "SWITCH",
    ]);
  });

  it("sorts numbers numerically, not as text", () => {
    expect(sorted([10, 2, 1])).toEqual([1, 2, 10]);
  });

  it("treats 0 and false as values, not as empty", () => {
    // isEmptyValue must not use falsiness, or a 0ms execution time would be
    // shoved to the bottom of the column.
    expect(sorted([5, 0, 3])).toEqual([0, 3, 5]);
    expect(sorted([true, false])).toEqual([false, true]);
  });
});

describe("compareValues", () => {
  it.each([
    ["Apple", "apple", 0],
    ["apple", "banana", -1],
    ["task_2", "task_10", -1],
    ["HTTP", "http", 0],
  ])("compares %s to %s", (a, b, expected) => {
    expect(Math.sign(compareValues(a, b))).toBe(expected);
  });

  it("compares numbers without stringifying them", () => {
    expect(Math.sign(compareValues(2, 10))).toBe(-1);
  });
});
