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
  const laneOfRun = ran.lanes.find((l) => l.id === run.lane)!;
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
  const isFailed = (task: any) => FAILED_STATUSES.includes(task.status);
  const isTaskOf = (failure: unknown) => (task: any) =>
    failure instanceof TaskFailure &&
    task.workflowTask.taskReferenceName === failure.ref;
  const thrownBy =
    run.thrownInPass === lastPass ? inLastPass.filter(isTaskOf(thrown)) : [];
  const lastWaitedFor = ownTasks.findLast((t) => t.continuation);
  const isMember = (task: any) => members.some((m) => m.task === task);
  const sinceItStarted = tasks.slice(tasks.findIndex(isMember));
  const ended = run.endedAt <= end;
  const notEnded = status === "RUNNING" ? IN_PROGRESS : CANCELED;
  /** What stopped the loop also failed the workflow, and the code called nothing in between. */
  const failedWorkflow =
    status === "FAILED" &&
    thrown !== undefined &&
    main.error === thrown &&
    laneOfRun.callsMade === run.callsAtEnd &&
    (lane === "main" || tasks.some((t) => isTaskOf(thrown)(t) && isFailed(t)));

  // the latest attempt of each task, without the iterations of a server loop in another lane
  const latest = new Map<string, any>();
  members
    .map((m) => m.task)
    .filter((t) => !t.loopOverTask || laneOf(t) === lane)
    .forEach((t) => latest.set(t.referenceTaskName, t));
  const statuses = [...latest.values()].map((t) => t.status as TaskStatus);

  // the rules at the top of the test, in the same order
  const did = (): TaskStatus => {
    const failed = FAILED_STATUSES.find((s) => statuses.includes(s));
    if (statuses.includes(IN_PROGRESS)) return IN_PROGRESS;
    if (failedWorkflow) return failed ?? TaskStatus.FAILED;
    if (!ended) return failed ?? notEnded;
    if (statuses.includes(CANCELED)) return CANCELED;
    return thrown ? COMPLETED_WITH_ERRORS : COMPLETED;
  };
  const didStatus = did();

  return {
    /** The status and the iterations that the page should show. */
    did: {
      status: didStatus,
      iteration: didStatus === COMPLETED ? (run.items ?? lastPass) : lastPass,
    },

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
    /** What stopped it is the failure of a task of its last pass. */
    stoppedInLastPass: thrownBy.length > 0,
    /** The same, and that task is in the lane of the loop. */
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
    /** The failure of a task in it failed the workflow, maybe after the loop. */
    workflowFailedByIt:
      status === "FAILED" && members.some((m) => isTaskOf(main.error)(m.task)),

    /**
     * No task of a `forEach` has its number of items. Only the tasks of its own lane have one, and a
     * fork made after it ended has none, or that of the next run.
     */
    itemsNotRecorded:
      run.items !== undefined &&
      !members.some(
        (m) => m.task.workflowTask.metadata.loopItems?.[run.name] === run.items,
      ),

    /**
     * The code made a call after it, in its lane, so it did not fail the workflow at once. The SDK
     * itself adds `fork`, `fork_join` and `throw`: these are not calls.
     */
    laneMadeCallAfter:
      ownTasks.length > 0 &&
      tasks
        .slice(tasks.indexOf(ownTasks.at(-1)) + 1)
        .some(
          (t) =>
            laneOf(t) === lane &&
            !isMember(t) &&
            !/^(fork|throw)/.test(t.referenceTaskName),
        ),

    /** It ended, but its lane did not end, and made no task after it that shows it. */
    endNotRecorded:
      ended &&
      status !== "COMPLETED" &&
      !ownTasks.some((t) => t.continuation?.done) &&
      sinceItStarted.every((t) => laneOf(t) !== lane || isMember(t)),
    /** Its lane has the mark of its end, on any task, and no task of the loop runs or failed. */
    laneAndTasksAreDone:
      tasks.some((t) => laneOf(t) === lane && t.continuation?.done) &&
      statuses.every((s) => s === COMPLETED || s === COMPLETED_WITH_ERRORS),
    lastPass,
    /** The status of a loop that did not end, in this execution. */
    ifNotEnded: notEnded,

    /** A `doWhile` records its condition after each pass. A pass that throws has no condition. */
    lastPassHasNoCondition:
      run.items === undefined &&
      lastWaitedFor !== undefined &&
      inLastPass.includes(lastWaitedFor) &&
      !Object.keys(lastWaitedFor.continuation.recorded ?? {}).some(
        (name) => name.replace(/_\d+$/, "") === `${run.name}_again`,
      ),
    /** Its tasks have several numbers of items: they are of several runs. */
    hasSeveralNumbersOfItems:
      new Set(
        members
          .map((m) => m.task.workflowTask.metadata.loopItems?.[run.name])
          .filter((n) => n !== undefined),
      ).size > 1,

    hasEndOfLaterRun: !!run.hasEndOfLaterRun,
    /** A run of this loop is in such a fork: its tasks can be drawn in this run. */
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
const twoMayBeDrawnAsOne = (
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

export const mayBeDrawnAsOne = (
  ran: Ran,
  recorded: Recorded,
  runs: LoopRun[],
) =>
  runs
    .slice(1)
    .every((run, i) => twoMayBeDrawnAsOne(ran, recorded, runs[i], run));
