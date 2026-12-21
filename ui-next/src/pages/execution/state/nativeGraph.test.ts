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
