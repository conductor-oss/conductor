import { TaskStatus, TaskType } from "types";
import { NEVER_THROWN, OwnException, TaskFailure, type Ran } from "./run";

/**
 * Stage 3: keep only what the server has recorded. In 40% of the workflows this is while the
 * workflow runs, or after it was stopped, so some loops did not end.
 *
 * When an exception fails the workflow, this also adds the TERMINATE task that shows it, to the
 * tasks and to the runs of the loops that it stopped.
 */

const { COMPLETED_WITH_ERRORS, FAILED, IN_PROGRESS, CANCELED } = TaskStatus;

export const record = (ran: Ran, r: () => number) => {
  const { main, lanes, refOf, madeAt, endOf } = ran;

  let status = main.error ? "FAILED" : "COMPLETED";
  let end = main.error ? main.end : Math.max(...lanes.map((l) => l.end));
  if (r() < 0.4) {
    const stopped = r();
    status =
      stopped < 0.6 ? "RUNNING" : stopped < 0.9 ? "TERMINATED" : "TIMED_OUT";
    end *= r();
  }

  let made = main.tasks;
  let terminate: any;
  if (status === "FAILED") {
    // the workflow fails in the same step: what the code called since its last wait does not run
    made = made.slice(0, main.tasksAtLast);
    const { error, handed } = main;
    if (
      error instanceof TaskFailure &&
      error === handed?.failure &&
      main.callsMade === handed.callsMade
    ) {
      // nothing was called after the failure: the task gets back the status it failed with
      made.findLast(
        (t) =>
          t.workflowTask.taskReferenceName === error.ref &&
          t.status === COMPLETED_WITH_ERRORS,
      ).status = error.status;
    } else {
      terminate = makeTerminate(ran, refOf("throw"));
      madeAt.set(terminate, end);
      madeAt.set(terminate.workflowTask, end);
      endOf.set(terminate, end);
      main.entries.push(terminate.workflowTask);
    }
  }

  const until = (list: any[]): any[] =>
    list
      .filter((entry) => madeAt.get(entry)! <= end)
      .map((entry) => ({
        ...entry,
        ...(entry.forkTasks && { forkTasks: entry.forkTasks.map(until) }),
        ...(entry.decisionCases && {
          decisionCases: Object.fromEntries(
            Object.entries<any[]>(entry.decisionCases).map(([key, list]) => [
              key,
              until(list),
            ]),
          ),
        }),
      }));

  /** The tasks whose failure the code got, or a JOIN that names one. */
  const failures = new Set(
    made.filter(
      (t) =>
        t.status === COMPLETED_WITH_ERRORS &&
        (t.failed ?? [t]).some((f: any) => !NEVER_THROWN.includes(f.taskType)),
    ),
  );

  const tasks = made
    .filter(
      (t) =>
        madeAt.get(t)! < end || (madeAt.get(t) === end && endOf.get(t) === end),
    )
    .sort((a, b) => madeAt.get(a)! - madeAt.get(b)!);
  if (terminate) tasks.push(terminate);
  tasks.forEach((t, i) => {
    t.taskId = `t-${i + 1}`;
    t.seq = i + 1;
  });
  tasks.forEach((t) => {
    const { failed, waited, recorded } = t;
    delete t.failed;
    delete t.waited;
    delete t.recorded;
    if (endOf.get(t)! > end) {
      t.status = status === "RUNNING" ? IN_PROGRESS : CANCELED;
      t.outputData = {};
      if (waited) t.continuation = {};
      return;
    }
    if (failed?.length > 0) {
      const names = failed.map((f: any) => `${f.taskDefName}/${f.taskId} `);
      t.reasonForIncompletion = `${names.join("")}completed with errors`;
    }
    if (waited) t.continuation = recorded ? { recorded } : {};
  });
  lanes
    .filter((lane) => lane.end <= end && tasks.includes(lane.last))
    .forEach((lane) => (lane.last.continuation.done = true));

  return {
    execution: {
      status,
      workflowDefinition: {
        metadata: { native: {} },
        tasks: until(main.entries),
      },
      tasks,
    },
    end,
    failures,
  };
};

/** The task that shows the exception that failed the workflow, after the last entry of the code. */
const makeTerminate = ({ main }: Ran, ref: string) => {
  const { error } = main;
  const at = (error instanceof OwnException && error.at) || [];
  const isTask = error instanceof TaskFailure;
  const entry = {
    name: isTask ? "TaskFailure" : "IllegalStateException",
    taskReferenceName: ref,
    type: TaskType.TERMINATE,
    inputParameters: {
      terminationReason: isTask
        ? `task ${error.ref} ${error.status}: failed`
        : "IllegalStateException: failed",
    },
    metadata: {
      lane: "main",
      ...(at.length > 0 && {
        loops: at.map((a) => a.run.name),
        passes: at.map((a) => a.pass),
        loopItems: Object.fromEntries(
          at.filter((a) => a.run.items).map(({ run }) => [run.name, run.items]),
        ),
      }),
    },
  };
  const task = {
    referenceTaskName: ref,
    taskDefName: entry.name,
    taskType: entry.type,
    workflowTask: entry,
    status: FAILED,
    outputData: {},
  };
  at.forEach(({ run, pass }) => {
    // a loop that ended before the code went on, and threw the exception again, is not in it
    if (run.callsAtEnd === main.callsMade) run.members.push({ task, pass });
    else run.isSplit = true;
  });
  return task;
};

export type Recorded = ReturnType<typeof record>;
