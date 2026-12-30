import { describe, expect, it } from "vitest";
import { TaskStatus, TaskType } from "types";
import {
  executionTasksToStatusMap,
  executionToWorkflowDef,
  iterationsHolding,
  lastPassOf,
} from "./executionMapper";
import { isIterationSummarized } from "../RightPanel/doWhileIterationHelpers";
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

  it("make each run's DO_WHILE task a task of the outer run, named in its outer pass", () => {
    const byRef = Object.fromEntries(
      shown.tasks.map((t: any) => [t.referenceTaskName, t]),
    );
    expect(byRef.regions.outputData.iteration).toBe(3);
    expect(byRef.pages_3.parentTaskReferenceName).toBe("regions");
    // its iterations are its own passes, not the outer pass it ran in
    expect(byRef.pages_3.iteration).toBe(2);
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

// conductor#2085 review: an outer doWhile of 5 passes, each calling `other` and then an inner
// doWhile of 2 passes calling `step`
const outerInnerTasks = (() => {
  const out: any[] = [];
  let step = 0;
  const ord = (name: string, n: number) => (n === 1 ? name : `${name}_${n}`);
  for (let o = 1; o <= 5; o++) {
    out.push(entry(ord("other", o), { loops: ["outer"], passes: [o] }));
    for (let i = 1; i <= 2; i++) {
      step++;
      out.push(
        entry(ord("step", step), {
          loops: ["outer", "inner"],
          passes: [o, i],
        }),
      );
    }
  }
  return out;
})();

describe("an inner loop that makes fewer passes than the outer one", () => {
  const shown: any = withNativeGraph(nativeOf(outerInnerTasks));
  const byRef = Object.fromEntries(
    shown.tasks.map((t: any) => [t.referenceTaskName, t]),
  );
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

  it("gives each run of the inner loop its own two iterations", () => {
    for (const ref of ["inner", "inner_2", "inner_3", "inner_4", "inner_5"]) {
      expect(byRef[ref].iteration).toBe(2);
      expect(byRef[ref].outputData.iteration).toBe(2);
      expect(
        Object.keys(byRef[ref].outputData).filter((k) => k !== "iteration"),
      ).toEqual(["1", "2"]);
    }
  });

  it("draws each outer iteration with its own call and its own run of the inner loop", () => {
    expect(drawn()("outer")).toEqual(["other_5", "inner_5"]);
    expect(drawn({ outer: 2 })("outer")).toEqual(["other_2", "inner_2"]);
    expect(drawn({ outer: 3, inner_3: 1 })("inner_3")).toEqual(["step_5"]);
    expect(drawn({ outer: 3 })("inner_3")).toEqual(["step_6"]);
  });

  it("shows each run of the inner loop with its status in the outer iteration selected", () => {
    for (const outer of [1, 3, 5]) {
      const ref = outer === 1 ? "inner" : `inner_${outer}`;
      const [def] = executionToWorkflowDef(
        shown as any,
        [],
        [{ doWhileTaskReferenceName: "outer", selectedIteration: outer }],
      );
      expect(find((def as any).tasks, ref).executionData.status).toBe(
        TaskStatus.COMPLETED,
      );
    }
  });

  it("selects the iterations that draw a task: the outer pass, then the inner one", () => {
    expect(iterationsHolding(shown.tasks, byRef.other_2)).toEqual([
      { doWhileTaskReferenceName: "outer", selectedIteration: 2 },
    ]);
    expect(iterationsHolding(shown.tasks, byRef.step_5)).toEqual([
      { doWhileTaskReferenceName: "outer", selectedIteration: 3 },
      { doWhileTaskReferenceName: "inner_3", selectedIteration: 1 },
    ]);
    expect(iterationsHolding(shown.tasks, byRef.inner_4)).toEqual([
      { doWhileTaskReferenceName: "outer", selectedIteration: 4 },
    ]);
    // and the selection draws it
    expect(drawn({ outer: 3, inner_3: 1 })("inner_3")).toContain("step_5");
  });
});

// the inner loop runs as many times as the outer pass it is in, as the SDK tags its calls (each
// call names its call site)
const growingTasks = (() => {
  const out: any[] = [];
  let step = 0;
  const ord = (name: string, n: number) => (n === 1 ? name : `${name}_${n}`);
  for (let o = 1; o <= 5; o++) {
    out.push(
      entry(ord("other", o), { loops: ["outer"], passes: [o], site: "W:34" }),
    );
    for (let i = 1; i <= o; i++) {
      step++;
      out.push(
        entry(ord("step", step), {
          loops: ["outer", "inner"],
          passes: [o, i],
          site: "W:36",
        }),
      );
    }
  }
  return out;
})();

describe("the count of times a loop and a call in it ran", () => {
  const shown: any = withNativeGraph(nativeOf(growingTasks));
  const drawn = (selection: Record<string, number> = {}) => {
    const [def] = executionToWorkflowDef(
      shown as any,
      [],
      Object.entries(selection).map(([ref, selectedIteration]) => ({
        doWhileTaskReferenceName: ref,
        selectedIteration,
      })),
    );
    return (ref: string) => find((def as any).tasks, ref)?.executionData;
  };

  it("counts a loop's iterations on its box", () => {
    expect(drawn()("outer").attempts).toBe(5);
    expect(drawn()("inner_5").attempts).toBe(5);
    expect(drawn({ outer: 4 })("inner_4").attempts).toBe(4);
    expect(drawn({ outer: 2 })("inner_2").attempts).toBe(2);
  });

  it("counts, on a call, the iterations of its loop's run it ran in", () => {
    expect(drawn()("other_5").attempts).toBe(5);
    expect(drawn({ outer: 2 })("other_2").attempts).toBe(5);
    expect(drawn({ outer: 4 })("step_10").attempts).toBe(4);
    expect(drawn({ outer: 4, inner_4: 3 })("step_9").attempts).toBe(4);
    expect(drawn({ outer: 1 })("step").attempts).toBe(1);
  });
});

describe("the count of a call made several times in one iteration", () => {
  // inner pass i calls `step` i times, from one line of the code
  const tasks = (() => {
    const out: any[] = [];
    let step = 0;
    const ord = (name: string, n: number) => (n === 1 ? name : `${name}_${n}`);
    for (let i = 1; i <= 4; i++) {
      for (let k = 1; k <= i; k++) {
        step++;
        out.push(
          entry(ord("step", step), {
            loops: ["inner"],
            passes: [i],
            site: "W:39",
          }),
        );
      }
    }
    return out;
  })();
  const shown: any = withNativeGraph(nativeOf(tasks));

  it("is the iterations it ran in, not the calls", () => {
    for (const [selectedIteration, ref] of [
      [3, "step_5"],
      [4, "step_10"],
      [1, "step"],
    ] as const) {
      const [def] = executionToWorkflowDef(
        shown as any,
        [],
        [{ doWhileTaskReferenceName: "inner", selectedIteration }],
      );
      expect(find((def as any).tasks, ref).executionData.attempts).toBe(4);
    }
  });
});

describe("the count of a call in a case of a switch", () => {
  // each pass runs a SWITCH whose taken case calls `step`; the case not taken shows the call it
  // would have made, which has no task
  const entries: any[] = [];
  for (let pass = 1; pass <= 4; pass++) {
    const odd = pass % 2 === 1;
    const call = (ref: string) =>
      entry(ref, {
        loops: ["inner"],
        passes: [pass],
        site: odd ? "W:44" : "W:43",
      });
    entries.push({
      ...entry(`parity_${pass}`, {
        loops: ["inner"],
        passes: [pass],
        site: "W:42",
      }),
      type: TaskType.SWITCH,
      decisionCases: {
        odd: [odd ? call(`step_${pass}`) : call(`step_if_odd_${pass}`)],
        even: [odd ? call(`step_if_even_${pass}`) : call(`step_${pass}`)],
      },
    });
  }
  const execution = nativeOf(entries);
  execution.tasks = entries.flatMap((e, i) => [
    { ...ran(e, i * 2 + 1), taskType: TaskType.SWITCH },
    ran(
      Object.values(e.decisionCases as Record<string, any[]>)
        .flat()
        .find((c: any) => !c.taskReferenceName.includes("_if_")),
      i * 2 + 2,
    ),
  ]);
  const shown: any = withNativeGraph(execution);

  it("counts the iterations the taken case's call ran in, and nothing on the call not made", () => {
    const [def] = executionToWorkflowDef(
      shown as any,
      [],
      [{ doWhileTaskReferenceName: "inner", selectedIteration: 3 }],
    );
    const tasks = (def as any).tasks;
    expect(
      find(tasks, "inner").loopOver.map((e: any) => e.taskReferenceName),
    ).toEqual(["parity_3"]);
    const parity = find(tasks, "inner").loopOver[0];
    expect(parity.executionData.attempts).toBe(4);
    expect(parity.decisionCases.odd[0].executionData.attempts).toBe(2);
    expect(parity.decisionCases.even[0].executionData.attempts).toBe(0);
  });
});

// conductor#2085 review: a forEach of one task call is a DO_WHILE the server runs. The server marks
// it, and each task of its body, `loopOverTask`, and names no parent on them.
const serverLoop = (ref: string, items: number, metadata = {}) => {
  const body = entry(`${ref}_task`);
  const loop = {
    ...entry(ref, metadata),
    type: TaskType.DO_WHILE,
    loopOver: [body],
  };
  const passes = Array.from({ length: items }, (_, i) => i + 1);
  return {
    loop,
    tasks: [
      {
        ...ran(loop, 0),
        taskType: TaskType.DO_WHILE,
        loopOverTask: true,
        iteration: items,
        outputData: {
          iteration: items,
          ...Object.fromEntries(
            passes.map((n) => [n, { [`${ref}_task`]: {} }]),
          ),
        },
      },
      ...passes.map((n) => ({
        ...ran(body, 0),
        referenceTaskName: `${ref}_task__${n}`,
        loopOverTask: true,
        iteration: n,
      })),
    ],
  };
};

const executionOf = (tasks: any[], entries: any[], status = "COMPLETED") => ({
  ...nativeOf(entries),
  status,
  tasks: tasks.map((t, i) => ({ ...t, taskId: `t-${i + 1}`, seq: i + 1 })),
});

const byReference = (execution: any) =>
  Object.fromEntries(
    execution.tasks.map((t: any) => [t.referenceTaskName, t]),
  ) as Record<string, any>;

describe("a loop the server runs, in a loop of the code", () => {
  const entries: any[] = [];
  const tasks: any[] = [];
  for (let o = 1; o <= 5; o++) {
    const tag = { loops: ["outer"], passes: [o] };
    const other = entry(o === 1 ? "other" : `other_${o}`, {
      ...tag,
      site: "W:24",
    });
    const items = serverLoop(o === 1 ? "items" : `items_${o}`, 2, {
      ...tag,
      site: "W:25",
    });
    entries.push(other, items.loop);
    tasks.push(ran(other, 0), ...items.tasks);
  }
  const shown: any = withNativeGraph(executionOf(tasks, entries));
  const byRef = byReference(shown);

  it("keeps its own iterations, not the outer pass it ran in", () => {
    for (const ref of ["items", "items_2", "items_5"]) {
      expect(byRef[ref].iteration).toBe(2);
      expect(byRef[ref].parentTaskReferenceName).toBe("outer");
    }
    expect(byRef.other_5.iteration).toBe(5);
  });

  it("is not a step of the loop around it, whose iterations the panel would list", () => {
    const map: any = executionTasksToStatusMap(shown.tasks);
    expect(map.items_5.parentLoop).toBeUndefined();
    expect(map.items_5_task.parentLoop.referenceTaskName).toBe("items_5");
  });

  it("is drawn in the outer pass it ran in", () => {
    for (const [selectedIteration, ref] of [
      [1, "items"],
      [2, "items_2"],
      [5, "items_5"],
    ] as const) {
      const [def] = executionToWorkflowDef(
        shown,
        [],
        [{ doWhileTaskReferenceName: "outer", selectedIteration }],
      );
      const drawn = find((def as any).tasks, ref);
      expect(drawn.executionData.attempts).toBe(2);
      expect(drawn.executionData.status).toBe(TaskStatus.COMPLETED);
    }
  });

  it("a link to a task of its body selects the outer pass that draws it", () => {
    expect(iterationsHolding(shown.tasks, byRef.items_2_task__1)).toEqual([
      { doWhileTaskReferenceName: "outer", selectedIteration: 2 },
    ]);
  });
});

describe("two loops the server runs, one after the other", () => {
  it("do not list each other's iterations", () => {
    const first = serverLoop("first", 4);
    const second = serverLoop("second", 2);
    const shown: any = withNativeGraph(
      executionOf([...first.tasks, ...second.tasks], [first.loop, second.loop]),
    );
    const map: any = executionTasksToStatusMap(shown.tasks);
    expect(map.second.parentLoop).toBeUndefined();
    expect(map.second_task.parentLoop.referenceTaskName).toBe("second");
  });
});

describe("a forEach that did not reach every item", () => {
  const item = (ref: string, pass: number) =>
    entry(ref, {
      loops: ["orders"],
      passes: [pass],
      loopItems: { orders: 5 },
    });
  const loopOf = (statuses: TaskStatus[], after: any[], status: string) => {
    const entries = statuses.map((_, i) => item(`call_${i + 1}`, i + 1));
    const tasks = entries.map((e, i) => ({
      ...ran(e, 0),
      status: statuses[i],
    }));
    return byReference(
      withNativeGraph(
        executionOf(
          [...tasks, ...after.map((e) => ran(e, 0))],
          [...entries, ...after],
          status,
        ),
      ),
    ).orders;
  };
  const { COMPLETED, IN_PROGRESS } = TaskStatus;

  it.each([
    TaskStatus.FAILED,
    TaskStatus.FAILED_WITH_TERMINAL_ERROR,
    TaskStatus.TIMED_OUT,
    TaskStatus.CANCELED,
  ])("is %s, with the passes it made", (failed) => {
    const loop = loopOf([COMPLETED, failed], [], "FAILED");
    expect(loop.status).toBe(failed);
    expect(loop.iteration).toBe(2);
    expect(loop.outputData.iteration).toBe(2);
  });

  it("has the passes it made while it runs", () => {
    expect(loopOf([COMPLETED, IN_PROGRESS], [], "RUNNING").iteration).toBe(2);
    // between two items
    const between = loopOf([COMPLETED, COMPLETED], [], "RUNNING");
    expect(between.iteration).toBe(2);
    expect(between.status).toBe(IN_PROGRESS);
  });

  it("has the passes it made when the run was stopped between two items", () => {
    expect(loopOf([COMPLETED], [], "TERMINATED").iteration).toBe(1);
  });

  it("has one per item once it ended, also those that called nothing", () => {
    expect(loopOf([COMPLETED, COMPLETED], [], "COMPLETED").iteration).toBe(5);
    expect(
      loopOf([COMPLETED, COMPLETED], [entry("after")], "RUNNING").iteration,
    ).toBe(5);
  });

  it("is completed when the code caught the failure", () => {
    const loop = loopOf(
      [COMPLETED, TaskStatus.COMPLETED_WITH_ERRORS, COMPLETED],
      [],
      "COMPLETED",
    );
    expect(loop.status).toBe(COMPLETED);
    expect(loop.iteration).toBe(5);
  });
});

describe("a forEach that failed, with the failure caught around it", () => {
  it("has the passes it made, and completed with errors", () => {
    const tag = (pass: number) => ({
      loops: ["orders"],
      passes: [pass],
      loopItems: { orders: 5 },
    });
    const entries = [
      entry("step", tag(1)),
      entry("boom", tag(2)),
      entry("after"),
    ];
    const loop = byReference(
      withNativeGraph(
        executionOf(
          entries.map((e, i) => ({
            ...ran(e, 0),
            status:
              i === 1 ? TaskStatus.COMPLETED_WITH_ERRORS : TaskStatus.COMPLETED,
          })),
          entries,
        ),
      ),
    ).orders;
    expect(loop.status).toBe(TaskStatus.COMPLETED_WITH_ERRORS);
    expect(loop.iteration).toBe(2);
  });
});

/**
 * As the SDK records a body that catches the failure of `boom`, and may call `undo` and throw it
 * again: a failure that leaves the workflow is a TERMINATE entry whose reason names its task.
 */
describe("a loop whose body catches the failure of a step", () => {
  const { COMPLETED, COMPLETED_WITH_ERRORS, FAILED } = TaskStatus;
  const step = (
    ref: string,
    passes: number[],
    loops = ["orders"],
    loopItems: Record<string, number> = { regions: 3, orders: 5 },
  ) => entry(ref, { lane: "main", loops, passes, loopItems });
  const thrown = (ref: string, exception = "TaskFailure") => ({
    ...entry("throw", { lane: "main" }),
    name: exception,
    type: TaskType.TERMINATE,
    inputParameters: {
      terminationReason: `task ${ref} FAILED_WITH_TERMINAL_ERROR: item 2`,
    },
  });
  const other = entry("other", { lane: "main" });
  const statusFor = (e: any) => {
    if (e.type === TaskType.TERMINATE) return FAILED;
    return e.name === "boom" ? COMPLETED_WITH_ERRORS : COMPLETED;
  };
  const rowsOf = (entries: any[]) =>
    entries.map((e) => ({ ...ran(e, 0), status: statusFor(e) }));
  const loopsOf = (
    entries: any[],
    status: string,
    rows: any[] = rowsOf(entries),
  ) => byReference(withNativeGraph(executionOf(rows, entries, status)));
  const undone = [step("step", [1]), step("boom", [2]), step("undo", [2])];

  describe("and throws it again", () => {
    it("is failed, with the passes it made", () => {
      const { orders } = loopsOf([...undone, thrown("boom")], "FAILED");
      expect(orders.status).toBe(FAILED);
      expect(orders.iteration).toBe(2);
      expect(Object.keys(orders.outputData)).toEqual(["1", "2", "iteration"]);
    });

    it("is failed when the exception is a subclass of TaskFailure", () => {
      const { orders } = loopsOf(
        [...undone, thrown("boom", "OrderFailure")],
        "FAILED",
      );
      expect(orders.status).toBe(FAILED);
    });

    it("is failed when it was the last item", () => {
      const { orders } = loopsOf(
        [
          step("step", [4]),
          step("boom", [5]),
          step("undo", [5]),
          thrown("boom"),
        ],
        "FAILED",
      );
      expect(orders.status).toBe(FAILED);
      expect(orders.iteration).toBe(5);
    });

    it("is failed when it is a doWhile, which has no items", () => {
      const { orders } = loopsOf(
        [
          step("step", [1], ["orders"], {}),
          step("boom", [2], ["orders"], {}),
          step("undo", [2], ["orders"], {}),
          thrown("boom"),
        ],
        "FAILED",
      );
      expect(orders.status).toBe(FAILED);
      expect(orders.iteration).toBe(2);
    });

    it("is failed with the loop around it, each with the passes it made", () => {
      const nested = ["regions", "orders"];
      const { regions, orders } = loopsOf(
        [
          step("load", [1], ["regions"]),
          step("step", [1, 1], nested),
          step("boom", [1, 2], nested),
          step("undo", [1, 2], nested),
          thrown("boom"),
        ],
        "FAILED",
      );
      expect(orders.status).toBe(FAILED);
      expect(orders.iteration).toBe(2);
      expect(regions.status).toBe(FAILED);
      expect(regions.iteration).toBe(1);
    });

    it("is failed when the step is in a loop the server ran", () => {
      const body = { ...entry("lines_task", { lane: "main" }), name: "boom" };
      const lines = {
        ...step("lines", [2]),
        type: TaskType.DO_WHILE,
        loopOver: [body],
      };
      const entries = [
        step("step", [1]),
        lines,
        step("undo", [2]),
        thrown("lines_task"),
      ];
      const [first, loop, undo, end] = rowsOf(entries);
      const failed = {
        ...ran(body, 0),
        referenceTaskName: "lines_task__1",
        status: COMPLETED_WITH_ERRORS,
        iteration: 1,
        loopOverTask: true,
      };
      const { orders } = loopsOf(entries, "FAILED", [
        first,
        { ...loop, taskType: TaskType.DO_WHILE, iteration: 1 },
        failed,
        undo,
        end,
      ]);
      expect(orders.status).toBe(FAILED);
      expect(orders.iteration).toBe(2);
    });
  });

  describe("and throws it again after a loop in the pass went on", () => {
    it("is failed, and the loop in the pass is completed", () => {
      const nested = ["orders", "lines"];
      const items = { orders: 5, lines: 2 };
      const { orders, lines } = loopsOf(
        [
          step("step", [1], ["orders"], items),
          step("boom", [2, 1], nested, items),
          step("step_2", [2, 2], nested, items),
          step("undo", [2], ["orders"], items),
          thrown("boom"),
        ],
        "FAILED",
      );
      expect(orders).toMatchObject({ status: FAILED, iteration: 2 });
      expect(lines).toMatchObject({ status: COMPLETED, iteration: 2 });
    });
  });

  describe("in an async lane", () => {
    const inLane = {
      ...entry("boom", { lane: "fork.0", loops: ["orders"], passes: [2] }),
    };
    const fork = {
      ...step("fork", [2]),
      type: TaskType.FORK_JOIN,
      forkTasks: [[inLane]],
    };
    const join = { ...entry("join", { lane: "main" }), type: TaskType.JOIN };
    const joinInLoop = { ...step("join", [2]), type: TaskType.JOIN };
    const undoAfter = entry("undo", { lane: "main" });
    // a JOIN of a lane that failed is completed with errors, and names the task that did
    const joinOf = (taskId: string) => ({
      taskType: TaskType.JOIN,
      status: COMPLETED_WITH_ERRORS,
      reasonForIncompletion: `boom/${taskId} completed with errors`,
    });
    const drawn = (after: any[], status: string) => {
      const entries = [step("step", [1]), fork, ...after];
      const rows = rowsOf([step("step", [1]), fork, inLane, ...after]).map(
        (row) =>
          row.referenceTaskName === "join" ? { ...row, ...joinOf("t-3") } : row,
      );
      return loopsOf(entries, status, rows).orders;
    };

    it("is completed when the code joined the lane after the loop", () => {
      const completed = { status: COMPLETED, iteration: 5 };
      expect(drawn([join, undoAfter], "COMPLETED")).toMatchObject(completed);
      expect(drawn([join, undoAfter, thrown("boom")], "FAILED")).toMatchObject(
        completed,
      );
    });

    it("is completed when nobody answered a human task of a lane the body joined", () => {
      const approve = { ...inLane, type: TaskType.HUMAN };
      const forked = { ...fork, forkTasks: [[approve]] };
      const [first, start, human, joined, last] = rowsOf([
        step("step", [1]),
        forked,
        approve,
        joinInLoop,
        other,
      ]);
      const { orders } = loopsOf(
        [step("step", [1]), forked, joinInLoop, other],
        "COMPLETED",
        [
          first,
          start,
          {
            ...human,
            taskType: TaskType.HUMAN,
            outputData: { "conductor.failedStatus": "TIMED_OUT" },
          },
          { ...joined, ...joinOf("t-3") },
          last,
        ],
      );
      expect(orders).toMatchObject({ status: COMPLETED, iteration: 5 });
    });

    it("is stopped when the body joined a lane started before the loop", () => {
      const early = { ...entry("boom", { lane: "fork.0" }) };
      const forked = {
        ...entry("fork", { lane: "main" }),
        type: TaskType.FORK_JOIN,
        forkTasks: [[early]],
      };
      const [start, failed, first, joined, last] = rowsOf([
        forked,
        early,
        step("step", [1]),
        joinInLoop,
        other,
      ]);
      const { orders } = loopsOf(
        [forked, step("step", [1]), joinInLoop, other],
        "COMPLETED",
        [start, failed, first, { ...joined, ...joinOf("t-2") }, last],
      );
      expect(orders).toMatchObject({
        status: COMPLETED_WITH_ERRORS,
        iteration: 2,
      });
    });

    it("is stopped when a task of another lane is the last in the list", () => {
      const inLoop = (ref: string, lane: string) =>
        entry(ref, { lane, loops: ["orders"], passes: [2] });
      const slow = inLoop("slow", "fork.1");
      const lanes = [[inLoop("boom", "fork.0")], [slow]];
      const first = step("step", [1], ["orders"], {});
      const forked = {
        ...inLoop("fork", "main"),
        type: TaskType.FORK_JOIN,
        forkTasks: lanes,
      };
      const joined = { ...inLoop("join", "main"), type: TaskType.JOIN };
      const rows = rowsOf([first, forked, lanes[0][0], joined, slow, other]);
      rows[3] = { ...rows[3], ...joinOf("t-3") } as any;
      const { orders } = loopsOf(
        [first, forked, joined, other],
        "COMPLETED",
        rows,
      );
      expect(orders).toMatchObject({
        status: COMPLETED_WITH_ERRORS,
        iteration: 2,
      });
    });

    it("is stopped when the body joined the lane", () => {
      const undo = step("undo", [2]);
      expect(drawn([joinInLoop, undo, other], "COMPLETED")).toMatchObject({
        status: COMPLETED_WITH_ERRORS,
        iteration: 2,
      });
      expect(drawn([joinInLoop, undo, thrown("boom")], "FAILED")).toMatchObject(
        { status: FAILED, iteration: 2 },
      );
    });
  });

  describe("in a loop the server runs", () => {
    const bodyTask = { ...entry("inner_task", { lane: "main" }), name: "boom" };
    // two iterations of the server's loop, in item 2
    const drawn = (
      inputParameters: Record<string, any>,
      statuses: TaskStatus[],
      after: any[],
      status: string,
    ) => {
      const inner = {
        ...step("inner", [2]),
        type: TaskType.DO_WHILE,
        inputParameters,
        loopOver: [bodyTask],
      };
      const entries = [step("step", [1]), inner, ...after];
      const [first, loop, ...rest] = rowsOf(entries);
      return loopsOf(entries, status, [
        first,
        { ...loop, taskType: TaskType.DO_WHILE, iteration: 2 },
        ...statuses.map((bodyStatus, i) => ({
          ...ran(bodyTask, 0),
          referenceTaskName: `inner_task__${i + 1}`,
          status: bodyStatus,
          iteration: i + 1,
          loopOverTask: true,
        })),
        ...rest,
      ]).orders;
    };

    it.each([
      ["repeatUntil", {}],
      ["forEach", { _items: [1, 2] }],
    ])("is failed when nothing caught the failure of a %s", (_, input) => {
      const statuses = [
        COMPLETED_WITH_ERRORS,
        TaskStatus.FAILED_WITH_TERMINAL_ERROR,
      ];
      expect(drawn(input, statuses, [], "FAILED")).toMatchObject({
        status: TaskStatus.FAILED_WITH_TERMINAL_ERROR,
        iteration: 2,
      });
    });

    it("is stopped by the first item of a forEach, though the next one completed", () => {
      const statuses = [COMPLETED_WITH_ERRORS, COMPLETED];
      expect(
        drawn({ _items: [1, 2] }, statuses, [other], "COMPLETED"),
      ).toMatchObject({ status: COMPLETED_WITH_ERRORS, iteration: 2 });
    });
  });

  it("is completed when the step thrown has a longer reference", () => {
    const first = { ...entry("boom_2", { lane: "main" }), name: "boom" };
    const { orders } = loopsOf(
      [first, step("boom", [5]), step("undo", [5]), thrown("boom_2")],
      "FAILED",
    );
    expect(orders).toMatchObject({ status: COMPLETED, iteration: 5 });
  });

  it("is stopped in one pass of a loop around it that went on", () => {
    const nested = ["regions", "orders"];
    const { orders } = loopsOf(
      [
        step("step", [1, 1], nested),
        step("boom", [1, 2], nested),
        step("undo", [1, 2], nested),
        step("load", [2], ["regions"]),
        other,
      ],
      "COMPLETED",
    );
    expect(orders).toMatchObject({
      status: COMPLETED_WITH_ERRORS,
      iteration: 2,
    });
  });

  it("is failed when the reference of the step thrown has a space", () => {
    const charge = { ...step("charge card", [2]), name: "boom" };
    const { orders } = loopsOf(
      [step("step", [1]), charge, step("undo", [2]), thrown("charge card")],
      "FAILED",
    );
    expect(orders).toMatchObject({ status: FAILED, iteration: 2 });
  });

  it.each([
    ["a task that timed out", TaskType.SIMPLE, "TIMED_OUT"],
    ["a human task that was failed", TaskType.HUMAN, "FAILED"],
  ])("is stopped by %s", (_, type, failedStatus) => {
    const entries = [
      step("step", [1]),
      { ...step("boom", [2]), type },
      step("undo", [2]),
      other,
    ];
    const rows = rowsOf(entries).map((row) =>
      row.referenceTaskName === "boom"
        ? {
            ...row,
            taskType: type,
            outputData: { "conductor.failedStatus": failedStatus },
          }
        : row,
    );
    const { orders } = loopsOf(entries, "COMPLETED", rows);
    expect(orders).toMatchObject({
      status: COMPLETED_WITH_ERRORS,
      iteration: 2,
    });
  });

  describe("and does not go on to the next item", () => {
    it("is completed with errors, with the passes it made", () => {
      const { orders } = loopsOf([...undone, other], "COMPLETED");
      expect(orders.status).toBe(COMPLETED_WITH_ERRORS);
      expect(orders.iteration).toBe(2);
    });

    it("is completed with errors when it is a doWhile that ended on the failure", () => {
      const { orders } = loopsOf(
        [
          step("step", [1], ["orders"], {}),
          step("boom", [2], ["orders"], {}),
          other,
        ],
        "COMPLETED",
      );
      expect(orders.status).toBe(COMPLETED_WITH_ERRORS);
      expect(orders.iteration).toBe(2);
    });
  });

  describe("and goes on", () => {
    const completed = { status: COMPLETED, iteration: 5 };

    it("is completed when it called steps for later items", () => {
      expect(
        loopsOf([...undone, step("step_2", [3])], "COMPLETED").orders,
      ).toMatchObject(completed);
    });

    it("is completed when it was the last item", () => {
      expect(
        loopsOf([step("boom", [5]), step("undo", [5]), other], "COMPLETED")
          .orders,
      ).toMatchObject(completed);
    });

    it("is completed when the failure thrown after it is of a task outside it", () => {
      const entries = [
        { ...entry("charge", { lane: "main" }), name: "boom" },
        step("boom", [5]),
        step("undo", [5]),
        thrown("charge"),
      ];
      expect(loopsOf(entries, "FAILED").orders).toMatchObject(completed);
    });

    it("is completed when a loop in the pass tried the step again", () => {
      const nested = ["orders", "attempts"];
      const { orders, attempts } = loopsOf(
        [
          step("boom", [2, 1], nested),
          step("step", [2, 2], nested),
          entry("other", { lane: "main" }),
        ],
        "COMPLETED",
      );
      expect(orders).toMatchObject(completed);
      expect(attempts.status).toBe(COMPLETED);
      expect(attempts.iteration).toBe(2);
    });

    it("is completed when the failure was thrown after the later items", () => {
      const later = [3, 4, 5].map((n) => step(`step_${n}`, [n]));
      const { orders } = loopsOf(
        [step("step", [1]), step("boom", [2]), ...later, thrown("boom")],
        "FAILED",
      );
      expect(orders).toMatchObject(completed);
    });

    it("is completed when a later check of a repeatUntil passed", () => {
      const check = { ...entry("poll_check", { lane: "main" }), name: "poll" };
      const poll = {
        ...step("poll", [2]),
        type: TaskType.DO_WHILE,
        loopOver: [check],
      };
      const entries = [step("step", [1]), poll, other];
      const [first, loop, last] = rowsOf(entries);
      const checked = (n: number, status: TaskStatus) => ({
        ...ran(check, 0),
        referenceTaskName: `poll_check__${n}`,
        status,
        iteration: n,
        loopOverTask: true,
      });
      const { orders } = loopsOf(entries, "COMPLETED", [
        first,
        { ...loop, taskType: TaskType.DO_WHILE, iteration: 2 },
        checked(1, COMPLETED_WITH_ERRORS),
        checked(2, COMPLETED),
        last,
      ]);
      expect(orders).toMatchObject(completed);
    });

    it("is completed when the step completed in a later attempt", () => {
      const [first, failed, undo, last] = rowsOf([...undone, other]);
      const again = { ...failed, status: COMPLETED, retryCount: 1 };
      expect(
        loopsOf([...undone, other], "COMPLETED", [
          first,
          failed,
          again,
          undo,
          last,
        ]).orders,
      ).toMatchObject(completed);
    });

    it.each([
      ["followed by another step", [step("escalate", [2])]],
      ["the last step", []],
    ])("is completed after a human task nobody answered, %s", (_, after) => {
      const approve = { ...step("approve", [2]), type: TaskType.HUMAN };
      const entries = [step("step", [1]), approve, ...after, other];
      const rows = rowsOf(entries).map((row) =>
        row.referenceTaskName === "approve"
          ? {
              ...row,
              taskType: TaskType.HUMAN,
              status: COMPLETED_WITH_ERRORS,
              outputData: { "conductor.failedStatus": "TIMED_OUT" },
            }
          : row,
      );
      expect(loopsOf(entries, "COMPLETED", rows).orders).toMatchObject(
        completed,
      );
    });
  });
});

describe("a loop's end is known from its own lane", () => {
  const lane = (id: string, more = {}) => ({ lane: id, ...more });
  const item = (ref: string, pass: number, id: string) =>
    entry(
      ref,
      lane(id, { loops: ["orders"], passes: [pass], loopItems: { orders: 5 } }),
    );
  const run = (over: any, status = "RUNNING") => {
    const a = [item("a1", 1, "fork_1.0"), item("a2", 2, "fork_1.0")];
    const b = [entry("b1", lane("fork_1.1")), entry("b2", lane("fork_1.1"))];
    const fork = {
      ...entry("fork", lane("main")),
      type: TaskType.FORK_JOIN,
      forkTasks: [a, b],
    };
    const join = { ...entry("fork_join", lane("main")), type: TaskType.JOIN };
    return byReference(
      withNativeGraph(
        executionOf(
          [
            ran(fork, 0),
            ran(a[0], 0),
            { ...ran(join, 0), status: TaskStatus.IN_PROGRESS },
            { ...ran(a[1], 0), ...over },
            ran(b[0], 0),
            ran(b[1], 0),
          ],
          [fork, join],
          status,
        ),
      ),
    ).orders;
  };

  it("not from another lane going on, nor from the fork's JOIN", () => {
    const loop = run({});
    expect(loop.iteration).toBe(2);
    expect(loop.status).toBe(TaskStatus.IN_PROGRESS);
    expect(loop.endTime).toBe(0);
  });

  it("from the server's mark that the lane is done", () => {
    const loop = run({ continuation: { endTime: 5, done: true } });
    expect(loop.iteration).toBe(5);
    expect(loop.status).toBe(TaskStatus.COMPLETED);
  });

  it("is canceled when the execution stopped it between two items", () => {
    expect(run({}, "TERMINATED").status).toBe(TaskStatus.CANCELED);
  });

  it("not from a lane its body started being done", () => {
    const tag = { loops: ["orders"], passes: [1], loopItems: { orders: 5 } };
    const inner = entry("in_lane", lane("fork_1.0", tag));
    const fork = {
      ...entry("fork", lane("main", tag)),
      type: TaskType.FORK_JOIN,
      forkTasks: [[inner]],
    };
    const loop = byReference(
      withNativeGraph(
        executionOf(
          [
            ran(fork, 0),
            { ...ran(inner, 0), continuation: { endTime: 1, done: true } },
          ],
          [fork],
          "RUNNING",
        ),
      ),
    ).orders;
    expect(loop.iteration).toBe(1);
    expect(loop.status).toBe(TaskStatus.IN_PROGRESS);
  });
});

describe("a pass that called nothing", () => {
  const item = (ref: string, pass: number) =>
    entry(ref, { loops: ["orders"], passes: [pass], loopItems: { orders: 5 } });
  const entries = [item("one", 1), item("three", 3)];
  const shown: any = withNativeGraph(nativeOf(entries));
  const loop = byReference(shown).orders;

  it("is an iteration with an empty output, not one whose data was pruned", () => {
    for (const n of [2, 4, 5]) {
      expect(loop.outputData[n]).toEqual({});
      expect(isIterationSummarized(n, loop.outputData, false)).toBe(false);
    }
  });

  it("draws nothing when selected, and is not the one shown at first", () => {
    const drawn = (selection: any[]) => {
      const [def, map] = executionToWorkflowDef(shown, [], selection);
      return [refs(find((def as any).tasks, "orders").loopOver), map] as const;
    };
    expect(drawn([])[0]).toEqual(["three"]);
    expect(lastPassOf(shown.tasks, "orders")).toBe(3);
    const [empty, map] = drawn([
      { doWhileTaskReferenceName: "orders", selectedIteration: 4 },
    ]);
    expect(empty).toEqual([]);
    expect(map.orders.status).toBe(TaskStatus.COMPLETED);
  });
});

describe("a step retried in a loop", () => {
  it("is as its latest attempt, its iteration selected or not", () => {
    const steps = [inLoop("flaky", 1), inLoop("flaky_2", 2)];
    const shown: any = withNativeGraph(
      executionOf(
        [
          ran(steps[0], 0),
          { ...ran(steps[1], 0), status: TaskStatus.FAILED, retryCount: 0 },
          { ...ran(steps[1], 0), retryCount: 1 },
        ],
        steps,
      ),
    );
    for (const selection of [
      [],
      [{ doWhileTaskReferenceName: "transfers", selectedIteration: 2 }],
    ]) {
      const [def] = executionToWorkflowDef(shown, [], selection);
      expect(find((def as any).tasks, "flaky_2").executionData.status).toBe(
        TaskStatus.COMPLETED,
      );
    }
  });
});

describe("the loop a task is in", () => {
  const loopTask = (ref: string, loopOver: any[], more = {}) => {
    const e = { ...entry(ref), type: TaskType.DO_WHILE, loopOver };
    return {
      ...ran(e, 0),
      taskType: TaskType.DO_WHILE,
      loopOverTask: true,
      iteration: 2,
      ...more,
    };
  };
  const inBody = (e: any, n = 1) => ({
    ...ran(e, 0),
    taskType: e.type,
    referenceTaskName: `${e.taskReferenceName}__${n}`,
    loopOverTask: true,
    iteration: n,
  });
  const parents = (tasks: any[]) => {
    const map: any = executionTasksToStatusMap(tasks);
    return Object.fromEntries(
      Object.keys(map).map((k) => [k, map[k].parentLoop?.referenceTaskName]),
    );
  };

  it("is the one whose body holds it, not the loop before it", () => {
    const [a, b] = [entry("a"), entry("b")];
    expect(
      parents([
        loopTask("one", [a]),
        inBody(a),
        loopTask("two", [b]),
        inBody(b),
      ]),
    ).toEqual({ one: undefined, a: "one", two: undefined, b: "two" });
  });

  it("is found through forks, switches, dynamic forks and nested loops", () => {
    const [w, x, y, z] = ["w", "x", "y", "z"].map((r) => entry(r));
    const sw = {
      ...entry("sw"),
      type: TaskType.SWITCH,
      decisionCases: { yes: [w] },
      defaultCase: [x],
    };
    const fork = {
      ...entry("fork"),
      type: TaskType.FORK_JOIN,
      forkTasks: [[sw], [entry("side")]],
    };
    const dyn = { ...entry("dyn"), type: TaskType.FORK_JOIN_DYNAMIC };
    const inner = {
      ...entry("inner"),
      type: TaskType.DO_WHILE,
      loopOver: [y],
    };
    const outer = loopTask("outer", [fork, dyn, inner]);
    const innerTask = { ...inBody(inner), taskType: TaskType.DO_WHILE };
    const found = parents([
      outer,
      inBody(w),
      inBody(x),
      {
        ...inBody(dyn),
        inputData: { forkedTaskDefs: [z], forkedTasks: ["z"] },
      },
      inBody(z),
      innerTask,
      inBody(y),
    ]);
    expect(found).toMatchObject({
      w: "outer",
      x: "outer",
      z: "outer",
      inner: "outer",
      y: "inner__1",
    });
  });

  it("a link selects the outer pass for a task deep in a server loop's body", () => {
    const deep = entry("deep");
    const sw = {
      ...entry("sw"),
      type: TaskType.SWITCH,
      decisionCases: { yes: [deep] },
    };
    const tag = { loops: ["outer"], passes: [1] };
    const loop = loopTask("srv", [sw], { outputData: { 1: { deep: {} } } });
    Object.assign(loop.workflowTask, { metadata: tag });
    const later = entry("later", { loops: ["outer"], passes: [2] });
    const shown: any = withNativeGraph(
      executionOf(
        [loop, inBody(sw), inBody(deep), ran(later, 0)],
        [loop.workflowTask, later],
      ),
    );
    expect(iterationsHolding(shown.tasks, byReference(shown).deep__1)).toEqual([
      { doWhileTaskReferenceName: "outer", selectedIteration: 1 },
    ]);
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

  it("selects no iteration for a task of its loop", () => {
    const named = execution.tasks.map((t: any) =>
      t.taskType === TaskType.DO_WHILE
        ? t
        : { ...t, parentTaskReferenceName: "loop" },
    );
    expect(iterationsHolding(named, named[1])).toEqual([]);
  });

  it("counts its loop's iterations on its box", () => {
    const [def] = executionToWorkflowDef(execution as any, [], []);
    expect((def as any).tasks[0].executionData.attempts).toBe(2);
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
