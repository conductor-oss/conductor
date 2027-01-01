import {
  EMPTY_FILTERS,
  filtersToQueryText,
  parseQueryText,
  queryMentions,
  splitListParam,
  structuredClauses,
  unsearchableReason,
} from "./searchQuery";

describe("structuredClauses", () => {
  it("writes clauses in the shapes the search has always sent", () => {
    expect(
      structuredClauses(
        {
          workflowType: ["a", "b"],
          workflowId: "wf-1",
          correlationIds: ["c1"],
          idempotencyKey: ["k1", "k2"],
          excludeSubExecutions: true,
          status: ["FAILED"],
        },
        { includeStatus: true },
      ),
    ).toEqual([
      "workflowType IN (a,b)",
      "workflowId IN (wf-1)",
      "status IN (FAILED)",
      "correlationId IN (c1)",
      "idempotencyKey IN (k1,k2)",
      'parentWorkflowId=""',
    ]);
  });

  it("leaves status out when asked to", () => {
    expect(
      structuredClauses(
        { ...EMPTY_FILTERS, status: ["FAILED"] },
        { includeStatus: false },
      ),
    ).toEqual([]);
  });
});

describe("filtersToQueryText", () => {
  it("folds filters into query text and keeps the existing remainder", () => {
    expect(
      filtersToQueryText(
        { ...EMPTY_FILTERS, workflowType: ["order_flow"], status: ["FAILED"] },
        "input.orderId = '42'",
      ),
    ).toBe("workflowType IN (order_flow) AND input.orderId = '42'");
  });
});

describe("parseQueryText", () => {
  it("round-trips everything Filters mode can show", () => {
    const filters = {
      workflowType: ["a", "b"],
      workflowId: "wf-1",
      correlationIds: ["c1"],
      idempotencyKey: ["k1"],
      excludeSubExecutions: true,
      status: [],
    };
    const text = filtersToQueryText(filters, "");
    expect(parseQueryText(text)).toEqual({
      filters: {
        workflowType: ["a", "b"],
        workflowId: "wf-1",
        correlationIds: ["c1"],
        idempotencyKey: ["k1"],
        excludeSubExecutions: true,
      },
      remainder: "",
    });
  });

  it("recovers status and keeps unknown clauses as remainder", () => {
    expect(
      parseQueryText(
        "status IN (FAILED, TIMED_OUT) and input.orderId = '42' AND workflowType = 'x'",
      ),
    ).toEqual({
      filters: { status: ["FAILED", "TIMED_OUT"], workflowType: ["x"] },
      remainder: "input.orderId = '42'",
    });
  });

  it("reads a workflow ID written either way, but not a list of several", () => {
    expect(parseQueryText("workflowId = 'wf-1'").filters.workflowId).toBe(
      "wf-1",
    );
    expect(parseQueryText("workflowId IN (wf-1)").filters.workflowId).toBe(
      "wf-1",
    );
    expect(parseQueryText("workflowId IN (wf-1,wf-2)")).toEqual({
      filters: {},
      remainder: "workflowId IN (wf-1,wf-2)",
    });
  });

  it("leaves OR and grouped queries untouched", () => {
    const q = "workflowType = 'a' OR workflowType = 'b'";
    expect(parseQueryText(q)).toEqual({ filters: {}, remainder: q });
    const grouped = "(status = 'FAILED') AND workflowType IN (a)";
    expect(parseQueryText(grouped)).toEqual({
      filters: {},
      remainder: grouped,
    });
  });

  it("does not split on AND inside a quoted value", () => {
    expect(
      parseQueryText("output.note = 'salt AND pepper' AND workflowType IN (a)"),
    ).toEqual({
      filters: { workflowType: ["a"] },
      remainder: "output.note = 'salt AND pepper'",
    });
  });

  it("handles empty text", () => {
    expect(parseQueryText("  ")).toEqual({ filters: {}, remainder: "" });
  });
});

describe("queryMentions", () => {
  it("matches whole field names only", () => {
    expect(queryMentions("startTime > 1", "startTime")).toBe(true);
    expect(queryMentions("restartTimes > 1", "startTime")).toBe(false);
  });

  it("ignores dotted paths and quoted values", () => {
    expect(queryMentions("output.status = 'DECLINED'", "status")).toBe(false);
    expect(queryMentions("input.startTime > 1", "startTime")).toBe(false);
    expect(queryMentions("reason = 'status'", "status")).toBe(false);
    expect(queryMentions("a = 1 AND status IN (FAILED)", "status")).toBe(true);
    expect(queryMentions("(status = 'FAILED')", "status")).toBe(true);
  });
});

describe("unsearchableReason", () => {
  it("accepts ordinary IDs", () => {
    expect(unsearchableReason("ord-48210")).toBeNull();
    expect(
      unsearchableReason("3f2b8c1e-9a4d-4e6f-8b7a-1c2d3e4f5a0a"),
    ).toBeNull();
    expect(unsearchableReason("order_*")).toBeNull();
    expect(unsearchableReason("brand")).toBeNull();
  });

  it("refuses characters no backend can escape", () => {
    for (const v of [
      "a,b",
      "o'brien",
      'say "hi"',
      "f(x)",
      "x and y",
      "x OR y",
    ]) {
      expect(unsearchableReason(v)).not.toBeNull();
    }
  });
});

describe("splitListParam", () => {
  it("splits comma-joined values into one value each, without duplicates", () => {
    expect(splitListParam(["a,b", "b", " c "])).toEqual(["a", "b", "c"]);
    expect(splitListParam([])).toEqual([]);
  });
});
