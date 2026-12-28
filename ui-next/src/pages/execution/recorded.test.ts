import { describe, expect, it } from "vitest";
import { recordedValuesOf, shortType, valueText } from "./recorded";

const echo = {
  taskId: "t-1",
  referenceTaskName: "p_echo",
  status: "COMPLETED",
  endTime: 2000,
  workflowTask: { metadata: { lane: "main", continuation: 2 } },
  continuation: {
    endTime: 2001,
    recorded: {
      now_2: { value: "2026-12-08T07:04:17Z", type: "java.time.Instant" },
    },
  },
};

describe("recordedValuesOf", () => {
  it("lists what each continuation recorded, the first one's at the start", () => {
    const values = recordedValuesOf({
      startTime: 1000,
      nativeState: {
        bootstrap: {
          endTime: 1001,
          recorded: {
            order_id: { value: "ord-1", type: "java.lang.String" },
            limit: { value: 10000, type: "java.lang.Integer" },
          },
        },
      },
      tasks: [echo],
    } as any);
    expect(values).toEqual([
      {
        name: "order_id",
        value: "ord-1",
        type: "java.lang.String",
        continuation: "main #1",
        afterTask: undefined,
        afterTaskId: undefined,
      },
      {
        name: "limit",
        value: 10000,
        type: "java.lang.Integer",
        continuation: "main #1",
        afterTask: undefined,
        afterTaskId: undefined,
      },
      {
        name: "now_2",
        value: "2026-12-08T07:04:17Z",
        type: "java.time.Instant",
        continuation: "main #2",
        afterTask: "p_echo",
        afterTaskId: "t-1",
      },
    ]);
  });

  it("takes a value recorded without its type as it is, and an execution with none as empty", () => {
    expect(
      recordedValuesOf({
        nativeState: { bootstrap: { recorded: { n: 3 } } },
      } as any),
    ).toMatchObject([{ name: "n", value: 3, type: undefined }]);
    expect(recordedValuesOf({ tasks: [] } as any)).toEqual([]);
  });
});

describe("formatting", () => {
  it("shortens a Java type and shows a value as text", () => {
    expect(shortType("java.time.Instant")).toBe("Instant");
    expect(shortType("examples.SideEffects$Refund")).toBe("Refund");
    expect(shortType(undefined)).toBe("");
    expect(valueText("RF-1")).toBe("RF-1");
    expect(valueText({ a: 1 })).toBe('{"a":1}');
  });
});
