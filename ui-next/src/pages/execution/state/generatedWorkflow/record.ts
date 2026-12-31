import { TaskStatus, TaskType } from "types";
import { OwnException, StepFailure, type Ran } from "./run";

/**
 * Step 3: keep only what the server records of the run. In 40% of the workflows the run stops
 * partway, so that some loops are in progress or canceled.
 */

const { COMPLETED_WITH_ERRORS, FAILED, IN_PROGRESS, CANCELED } = TaskStatus;

export const record = (ran: Ran, r: () => number) => {
  const { entries, main, all, lanes, refOf, madeAt, endOf } = ran;

  let status = main.error ? "FAILED" : "COMPLETED";
  let end = main.error ? main.end : Math.max(...lanes.map((l) => l.end));
  if (r() < 0.4) {
    status = r() < 0.6 ? "RUNNING" : "TERMINATED";
    end *= r();
  }
  let terminate: any;
  if (status === "FAILED") {
    const { error } = main;
    if (
      error instanceof StepFailure &&
      error === main.handed &&
      main.steps === main.stepsWhenHanded
    ) {
      // let go as it was handed: the task gets back the status it failed with
      const failed = all.filter(
        (t) =>
          t.workflowTask.taskReferenceName === error.ref &&
          t.status === COMPLETED_WITH_ERRORS,
      );
      failed.at(-1).status = FAILED;
    } else {
      const at = error instanceof OwnException ? (error.at ?? []) : [];
      const entry = {
        name:
          error instanceof StepFailure
            ? "TaskFailure"
            : "IllegalStateException",
        taskReferenceName: refOf("throw"),
        type: TaskType.TERMINATE,
        inputParameters: {
          terminationReason:
            error instanceof StepFailure
              ? `task ${error.ref} FAILED: failed`
              : "IllegalStateException: failed",
        },
        metadata: {
          lane: "main",
          ...(at.length > 0 && {
            loops: at.map((a) => a.run.name),
            passes: at.map((a) => a.pass),
          }),
        },
      };
      madeAt.set(entry, end);
      entries.push(entry);
      terminate = {
        referenceTaskName: entry.taskReferenceName,
        taskDefName: entry.name,
        taskType: entry.type,
        workflowTask: entry,
        status: FAILED,
        iteration: 0,
        inputData: {},
        outputData: {},
      };
      madeAt.set(terminate, end);
      endOf.set(terminate, end);
      at.forEach((a) => a.run.members.push({ task: terminate, pass: a.pass }));
    }
  }

  // what the server had recorded when the execution stopped
  const until = (list: any[]): any[] =>
    list
      .filter((e) => madeAt.get(e)! <= end)
      .map((e) => {
        if (e.forkTasks) e.forkTasks = e.forkTasks.map(until);
        return e;
      });
  // the steps that failed and whose failure the code got: what the drawing has to find
  const failures = new Set(
    all.filter(
      (t) =>
        t.status === COMPLETED_WITH_ERRORS &&
        t.taskType !== TaskType.HUMAN &&
        (t.taskType !== TaskType.JOIN ||
          t.waitedFor.some((f: any) => f.taskType !== TaskType.HUMAN)),
    ),
  );
  const definition = until(entries);
  const tasks = all
    .filter(
      (t) =>
        madeAt.get(t)! < end || (madeAt.get(t) === end && endOf.get(t) === end),
    )
    .sort((a, b) => madeAt.get(a)! - madeAt.get(b)!);
  if (terminate) tasks.push(terminate);
  tasks.forEach((t, i) => {
    t.taskId = `t-${i + 1}`;
    t.seq = i + 1;
    t.startTime = i + 1;
    t.endTime = i + 1;
    if (endOf.get(t)! > end) {
      t.status = status === "RUNNING" ? IN_PROGRESS : CANCELED;
      t.outputData = {};
    }
  });
  tasks.forEach((t) => {
    if (t.waitedFor?.length > 0 && t.status === COMPLETED_WITH_ERRORS) {
      t.reasonForIncompletion = `${t.waitedFor.map((f: any) => `${f.taskDefName}/${f.taskId} `).join("")}completed with errors`;
    }
    delete t.waitedFor;
  });
  lanes.forEach((l) => {
    if (l.end <= end && tasks.includes(l.last))
      l.last.continuation = { done: true };
  });
  tasks.forEach((t) => {
    if (t.waited) t.continuation = { ...t.continuation };
    if (t.recorded && endOf.get(t)! <= end) {
      t.continuation = { ...t.continuation, recorded: t.recorded };
    }
    delete t.waited;
    delete t.recorded;
  });

  return {
    execution: {
      status,
      workflowDefinition: { metadata: { native: {} }, tasks: definition },
      tasks,
    },
    end,
    failures,
  };
};

export type Recorded = ReturnType<typeof record>;
