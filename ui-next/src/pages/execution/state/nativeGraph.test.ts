import { describe, expect, it } from "vitest";
import { TaskStatus, TaskType } from "types";
import { executionToWorkflowDef } from "./executionMapper";
import { withNativeGraph } from "./nativeGraph";

/**
 * A native execution is drawn from its run list: a loop of the code becomes a DO_WHILE whose
 * iterations are the passes it made, and the iteration selected draws only the tasks that ran in
 * it. A JSON execution's DO_WHILE is drawn as it is defined.
 */

const entry = (ref: string, metadata: Record<string, unknown> = {}) => ({
  name: ref.replace(/_\d+$/, ""),
  taskReferenceName: ref,
  type: TaskType.SIMPLE,
  inputParameters: {},
  metadata,
});

const inLoop = (ref: string, pass: number) =>
  entry(ref, {
    loops: ["transfers"],
    passes: [pass],
    loopItems: { transfers: 4 },
  });

const ran = (workflowTask: any, seq: number) => ({
  taskId: `t-${seq}`,
  referenceTaskName: workflowTask.taskReferenceName,
  taskDefName: workflowTask.name,
  taskType: TaskType.SIMPLE,
  workflowTask,
  status: TaskStatus.COMPLETED,
  seq,
  scheduledTime: seq,
  startTime: seq,
  endTime: seq,
  iteration: 0,
  inputData: {},
  outputData: { seq },
});

// a forEach over four items whose code body called `process` for items 1 and 3 only, and
// `check` for every item
const definitionTasks = [
  entry("validate"),
  inLoop("check", 1),
  inLoop("process", 1),
  inLoop("check_2", 2),
  inLoop("check_3", 3),
  inLoop("process_2", 3),
  inLoop("check_4", 4),
  entry("notify"),
];

const nativeExecution = () => ({
  workflowId: "wf-1",
  workflowName: "transfers",
  status: "COMPLETED",
  workflowDefinition: {
    name: "transfers",
    version: 1,
    metadata: { native: { protocol: 2 } },
    tasks: definitionTasks,
  },
  tasks: definitionTasks.map((t, i) => ran(t, i + 1)) as any[],
});

const refs = (list: any[] = []) => list.map((t) => t.taskReferenceName);

describe("a native execution drawn from its run list", () => {
  const shown: any = withNativeGraph(nativeExecution());

  it("puts the entries of a loop of the code in a DO_WHILE named after it", () => {
    const tasks = shown.workflowDefinition.tasks;
    expect(refs(tasks)).toEqual(["validate", "transfers", "notify"]);
    expect(tasks[1].type).toBe(TaskType.DO_WHILE);
    expect(refs(tasks[1].loopOver)).toEqual([
      "check",
      "process",
      "check_2",
      "check_3",
      "process_2",
      "check_4",
    ]);
  });

  it("gives the loop a DO_WHILE task with one iteration per item, its tasks in their pass", () => {
    const loop = shown.tasks.find(
      (t: any) => t.referenceTaskName === "transfers",
    );
    expect(loop.taskType).toBe(TaskType.DO_WHILE);
    expect(loop.outputData.iteration).toBe(4);
    const byRef = Object.fromEntries(
      shown.tasks.map((t: any) => [t.referenceTaskName, t]),
    );
    expect(byRef.process_2.iteration).toBe(3);
    expect(byRef.process_2.parentTaskReferenceName).toBe("transfers");
    expect(byRef.validate.parentTaskReferenceName).toBeUndefined();
    // the DO_WHILE task comes just before the first task its loop ran
    expect(
      shown.tasks.map((t: any) => t.referenceTaskName).slice(0, 3),
    ).toEqual(["validate", "transfers", "check"]);
  });

  it("draws, in the iteration selected, only the tasks that ran in it", () => {
    const drawn = (iteration?: number) => {
      const [def] = executionToWorkflowDef(
        shown as any,
        [],
        iteration === undefined
          ? []
          : [
              {
                doWhileTaskReferenceName: "transfers",
                selectedIteration: iteration,
              },
            ],
      );
      return refs((def as any).tasks[1].loopOver);
    };
    expect(drawn(3)).toEqual(["check_3", "process_2"]);
    expect(drawn(2)).toEqual(["check_2"]);
    expect(drawn(1)).toEqual(["check", "process"]);
    expect(drawn()).toEqual(["check_4"]);
  });

  it("is applied once", () => {
    expect(withNativeGraph(shown)).toBe(shown);
  });
});

// three nested doWhile loops, as the SDK tags them: 3 regions, 2 pages each, 2 customers per page
const nestedTasks = (() => {
  const out: any[] = [];
  let page = 0;
  let customer = 0;
  const ord = (name: string, n: number) => (n === 1 ? name : `${name}_${n}`);
  for (let r = 1; r <= 3; r++) {
    for (let p = 1; p <= 2; p++) {
      page++;
      out.push(
        entry(ord("load_page", page), {
          loops: ["regions", "pages"],
          passes: [r, p],
        }),
      );
      for (let c = 1; c <= 2; c++) {
        customer++;
        out.push(
          entry(ord("notify_customer", customer), {
            loops: ["regions", "pages", "customers"],
            passes: [r, p, c],
          }),
        );
      }
    }
    out.push(
      entry(ord("publish_summary", r), { loops: ["regions"], passes: [r] }),
    );
  }
  return out;
})();

const nativeOf = (definitionTasks: any[]) => ({
  workflowId: "wf-3",
  status: "COMPLETED",
  workflowDefinition: {
    name: "nested",
    version: 1,
    metadata: { native: { protocol: 2 } },
    tasks: definitionTasks,
  },
  tasks: definitionTasks.map((t, i) => ran(t, i + 1)) as any[],
});

/** The drawn definition's entry with this reference, anywhere in it. */
const find = (list: any[] = [], ref: string): any => {
  for (const e of list) {
    if (e.taskReferenceName === ref) return e;
    const inner = find(e.loopOver, ref);
    if (inner) return inner;
  }
  return undefined;
};

describe("nested loops of the code", () => {
  const shown: any = withNativeGraph(nativeOf(nestedTasks));
  const drawn = (selection: Record<string, number> = {}) => {
    const [def] = executionToWorkflowDef(
      shown as any,
      [],
      Object.entries(selection).map(([ref, selectedIteration]) => ({
        doWhileTaskReferenceName: ref,
        selectedIteration,
      })),
    );
    return (ref: string) => refs(find((def as any).tasks, ref)?.loopOver);
  };

  it("give an inner loop one run per pass of the outer one, each named as repeated calls are", () => {
    const tasks = shown.workflowDefinition.tasks;
    expect(refs(tasks)).toEqual(["regions"]);
    expect(refs(tasks[0].loopOver)).toEqual([
      "pages",
      "publish_summary",
      "pages_2",
      "publish_summary_2",
      "pages_3",
      "publish_summary_3",
    ]);
    expect(refs(find(tasks, "pages_3").loopOver)).toEqual([
      "load_page_5",
      "customers_5",
      "load_page_6",
      "customers_6",
    ]);
    expect(refs(find(tasks, "customers_6").loopOver)).toEqual([
      "notify_customer_11",
      "notify_customer_12",
    ]);
  });

  it("make each run's DO_WHILE task a task of the outer run, in its outer pass", () => {
    const byRef = Object.fromEntries(
      shown.tasks.map((t: any) => [t.referenceTaskName, t]),
    );
    expect(byRef.regions.outputData.iteration).toBe(3);
    expect(byRef.pages_3.parentTaskReferenceName).toBe("regions");
    expect(byRef.pages_3.iteration).toBe(3);
    expect(byRef.pages_3.outputData.iteration).toBe(2);
    expect(byRef.customers_6.parentTaskReferenceName).toBe("pages_3");
    expect(byRef.customers_6.iteration).toBe(2);
    expect(byRef.notify_customer_12.parentTaskReferenceName).toBe(
      "customers_6",
    );
    expect(byRef.notify_customer_12.iteration).toBe(2);
    expect(Object.keys(byRef.regions.outputData[3]).sort()).toEqual([
      "pages_3",
      "publish_summary_3",
    ]);
  });

  it("draw, in each loop, only what ran in the iteration selected", () => {
    const last = drawn();
    expect(last("regions")).toEqual(["pages_3", "publish_summary_3"]);
    expect(last("pages_3")).toEqual(["load_page_6", "customers_6"]);
    expect(last("customers_6")).toEqual(["notify_customer_12"]);

    const first = drawn({ regions: 1, pages: 1, customers: 1 });
    expect(first("regions")).toEqual(["pages", "publish_summary"]);
    expect(first("pages")).toEqual(["load_page", "customers"]);
    expect(first("customers")).toEqual(["notify_customer"]);

    const middle = drawn({ regions: 2, pages_2: 1, customers_3: 2 });
    expect(middle("regions")).toEqual(["pages_2", "publish_summary_2"]);
    expect(middle("pages_2")).toEqual(["load_page_3", "customers_3"]);
    expect(middle("customers_3")).toEqual(["notify_customer_6"]);
  });

  it("start a new run where a loop's pass goes back down", () => {
    // the same doWhile run twice in a row by plain Java code around it
    const twice: any = withNativeGraph(
      nativeOf([
        entry("step", { loops: ["batch"], passes: [1] }),
        entry("step_2", { loops: ["batch"], passes: [2] }),
        entry("step_3", { loops: ["batch"], passes: [1] }),
      ]),
    );
    const tasks = twice.workflowDefinition.tasks;
    expect(refs(tasks)).toEqual(["batch", "batch_2"]);
    expect(refs(tasks[1].loopOver)).toEqual(["step_3"]);
  });
});

describe("a JSON execution", () => {
  const body = [entry("step")];
  const loopEntry = {
    name: "loop",
    taskReferenceName: "loop",
    type: TaskType.DO_WHILE,
    inputParameters: {},
    loopCondition: "$.loop['iteration'] < 2",
    loopOver: body,
  };
  const execution = {
    workflowId: "wf-2",
    status: "COMPLETED",
    workflowDefinition: {
      name: "json",
      version: 1,
      tasks: [loopEntry],
    },
    tasks: [
      {
        ...ran(loopEntry, 1),
        taskType: TaskType.DO_WHILE,
        iteration: 2,
        outputData: { iteration: 2, 1: { step: {} }, 2: { step: {} } },
      },
      { ...ran(body[0], 2), referenceTaskName: "step__1", iteration: 1 },
      { ...ran(body[0], 3), referenceTaskName: "step__2", iteration: 2 },
    ] as any[],
  };

  it("is not changed by the native drawing", () => {
    expect(withNativeGraph(execution)).toBe(execution);
  });

  it("draws its DO_WHILE as defined when its tasks name a parent of their own", () => {
    const named = {
      ...execution,
      tasks: execution.tasks.map((t: any) =>
        t.taskType === TaskType.DO_WHILE
          ? t
          : { ...t, parentTaskReferenceName: "loop" },
      ),
    };
    const [def] = executionToWorkflowDef(
      named as any,
      [],
      [{ doWhileTaskReferenceName: "loop", selectedIteration: 1 }],
    );
    expect(refs((def as any).tasks[0].loopOver)).toEqual(["step"]);
  });

  it("draws its DO_WHILE as defined in every iteration", () => {
    for (const selectedIteration of [1, 2]) {
      const [def] = executionToWorkflowDef(
        execution as any,
        [],
        [{ doWhileTaskReferenceName: "loop", selectedIteration }],
      );
      expect(refs((def as any).tasks[0].loopOver)).toEqual(["step"]);
    }
  });
});
