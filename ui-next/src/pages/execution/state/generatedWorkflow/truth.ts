import { TaskStatus, TaskType } from "types";
import type { Recorded } from "./record";
import { OwnException, TaskFailure, type LoopRun, type Ran } from "./run";

/**
 * Stage 4: say what each loop did, from the run itself. `nativeGraph.ts` does not see any of this:
 * it gets the recorded execution only.
 */

const { COMPLETED, COMPLETED_WITH_ERRORS, IN_PROGRESS, CANCELED } = TaskStatus;

export const FAILED_STATUSES = [
  TaskStatus.FAILED,
  TaskStatus.FAILED_WITH_TERMINAL_ERROR,
  TaskStatus.TIMED_OUT,
];

/**
 * One loop on the page. It is most often one run. Runs in a row of a loop in a plain Java `for`
 * can be drawn as one, which then ends as the last of them did.
 */
export const factsOf = (ran: Ran, recorded: Recorded, runs: LoopRun[]) => {
  const { main, loopsAround } = ran;
  const { failures, end } = recorded;
  const { status, tasks } = recorded.execution;
  const run = runs.at(-1)!;
  const { thrown, lane } = run;

  const laneOf = (task: any) => task.workflowTask.metadata.lane;
  const members = runs
    .flatMap((one) => one.members)
    .filter((m) => tasks.includes(m.task));
  const lastPass = Math.max(...members.map((m) => m.pass));
  const inLastPass = members
    .filter((m) => m.pass === lastPass)
    .map((m) => m.task);
  const ownTasks = members
    .map((m) => m.task)
    .filter((t) => laneOf(t) === lane && !t.loopOverTask);
  const isTaskOf = (failure: unknown) => (task: any) =>
    failure instanceof TaskFailure &&
    task.workflowTask.taskReferenceName === failure.ref;
  const thrownBy =
    run.thrownInPass === lastPass ? inLastPass.filter(isTaskOf(thrown)) : [];
  const isMember = (task: any) => members.some((m) => m.task === task);
  const sinceItStarted = tasks.slice(tasks.findIndex(isMember));
  const ended = run.endedAt <= end;
  const notEnded = status === "RUNNING" ? IN_PROGRESS : CANCELED;
  /** What stopped the loop also failed the workflow, and the code called nothing in between. */
  const failedWorkflow =
    status === "FAILED" &&
    thrown !== undefined &&
    lane === "main" &&
    main.error === thrown &&
    main.callsMade === run.callsAtEnd;

  // a task that is retried is as its last attempt, and one in progress or failed is as it is; an
  // iteration of a loop the server runs counts only for the lane that runs that loop
  const latest = new Map<string, TaskStatus>();
  members
    .filter(({ task }) => !task.loopOverTask || laneOf(task) === lane)
    .forEach(({ task }) => latest.set(task.referenceTaskName, task.status));
  const asItsTasks = [IN_PROGRESS, ...FAILED_STATUSES, CANCELED].find((s) =>
    [...latest.values()].includes(s),
  );
  const did = (): { status: TaskStatus; iteration: number } => {
    if (asItsTasks) return { status: asItsTasks, iteration: lastPass };
    if (!ended) return { status: notEnded, iteration: lastPass };
    if (!thrown) return { status: COMPLETED, iteration: run.items ?? lastPass };
    return {
      status: failedWorkflow ? TaskStatus.FAILED : COMPLETED_WITH_ERRORS,
      iteration: lastPass,
    };
  };

  return {
    /** The status and the iterations that the page should show. */
    did: did(),

    // how it ended
    /** It went through all its passes: its body handled any failure. */
    endedByItself: ended && !thrown,
    stoppedByTask: ended && thrown instanceof TaskFailure,
    stoppedByOwnException: ended && thrown instanceof OwnException,
    failedWorkflow,
    /** Passes of a `forEach` after the last one that has a task. */
    itemsLeft: run.items !== undefined && lastPass < run.items,
    isForEach: run.items !== undefined,

    // the failures that are recorded in its last pass
    ownTaskFailed: inLastPass.some(
      (t) => failures.has(t) && laneOf(t) === lane,
    ),
    joinFailed: inLastPass.some(
      (t) => failures.has(t) && t.taskType === TaskType.JOIN,
    ),
    lastTaskFailed: failures.has(ownTasks.at(-1)),
    /** The task that stopped it is in its last pass, or is in its last pass and its own lane. */
    stoppedInLastPass: thrownBy.length > 0,
    stoppedInOwnLane: thrownBy.some((t) => laneOf(t) === lane),
    /** After the failure that stopped it, a loop inside it made another pass. */
    innerLoopWentOn: thrownBy.some((task) =>
      loopsAround
        .get(task)!
        .filter((a) => !runs.includes(a.run))
        .some((a) =>
          a.run.members.some((m) => m.pass > a.pass && tasks.includes(m.task)),
        ),
    ),
    /** The failure of a task in its last pass failed the workflow, maybe after the loop. */
    workflowFailedByIt:
      status === "FAILED" && inLastPass.some(isTaskOf(main.error)),

    /** No task of a `forEach` has the number of items: only the tasks of its own lane have it. */
    itemsNotRecorded:
      run.items !== undefined &&
      !members.some((m) => m.task.workflowTask.metadata.loopItems?.[run.name]),

    /** It ended, but its lane did not end, and made no task after it that shows it. */
    endNotRecorded:
      ended &&
      status !== "COMPLETED" &&
      !ownTasks.some((t) => t.continuation?.done) &&
      sinceItStarted.every((t) => laneOf(t) !== lane || isMember(t)),
    /** The status of a loop that did not end, in this execution. */
    ifNotEnded: notEnded,

    hasEndOfLaterRun: !!run.hasEndOfLaterRun,
    /** This run, or another one of the loop, which can then be drawn partly in this one. */
    inMixedFork: main.runs.some(
      (one) => one.name === run.name && one.inMixedFork,
    ),
    isSplit: runs.some((one) => one.isSplit),
  };
};
export type Facts = ReturnType<typeof factsOf>;

/**
 * Whether two runs in a row of a loop may be drawn as one. The entries do not say where a run
 * starts, so they do not differ from one run when its lane made no task between them, and the
 * second starts at the pass that the first ended at, or at a later one.
 */
export const mayBeDrawnAsOne = (
  { loopsAround }: Ran,
  { execution: { tasks } }: Recorded,
  first: LoopRun,
  second: LoopRun,
) => {
  const membersOf = (run: LoopRun) =>
    run.members.filter((m) => tasks.includes(m.task));
  const [a, b] = [membersOf(first), membersOf(second)];
  const start = (members: typeof a) =>
    tasks.findIndex((t) => members.some((m) => m.task === t));
  /** The pass of each loop around the run. */
  const passesAround = (run: LoopRun) => {
    const around = loopsAround.get(run.members[0].task) ?? [];
    const depth = around.findIndex((x) => x.run === run);
    return around
      .slice(0, depth)
      .map((x) => x.pass)
      .join();
  };
  const between = tasks
    .slice(start(a), start(b))
    .filter((t) => t.workflowTask.metadata.lane === first.lane)
    .filter((t) => !a.some((m) => m.task === t));
  return (
    passesAround(first) === passesAround(second) &&
    between.length === 0 &&
    b[0].pass >= a.at(-1)!.pass
  );
};
