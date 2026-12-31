import { TaskStatus, TaskType } from "types";
import type { Recorded } from "./record";
import {
  OwnException,
  StepFailure,
  type DrawnRun,
  type LoopRun,
  type Ran,
} from "./run";

/** Step 4: what each loop did. The drawing does not see any of this. */

const { COMPLETED, COMPLETED_WITH_ERRORS, FAILED, IN_PROGRESS, CANCELED } =
  TaskStatus;

/** Whether what ended the loop failed the workflow, with no step made in between. */
const isThrownOut = ({ main }: Ran, { execution }: Recorded, run: LoopRun) =>
  execution.status === "FAILED" &&
  run.lane === "main" &&
  main.error === run.thrown &&
  main.steps === run.stepsAtEnd;

/** The status and the iterations of the loop, as the spec says to draw it. */
export const whatReallyHappened = (
  ran: Ran,
  recorded: Recorded,
  run: DrawnRun,
) => {
  const { status, tasks } = recorded.execution;
  const { end } = recorded;
  const members = run.members.filter((m) => tasks.includes(m.task));
  const reached = Math.max(...members.map((m) => m.pass));
  const latest = [
    ...new Map(
      members
        // an iteration of a loop the server runs counts for the lane that made that loop
        .filter(
          ({ task }) =>
            !task.loopOverTask ||
            task.workflowTask.metadata.lane === run.lane ||
            task.status !== FAILED,
        )
        .map((m) => [m.task.referenceTaskName, m.task.status]),
    ).values(),
  ];
  const asTasks = [IN_PROGRESS, FAILED, CANCELED].find((s) =>
    latest.includes(s),
  );
  if (asTasks) return { status: asTasks, iteration: reached };
  if (run.endedAt > end) {
    return {
      status: status === "RUNNING" ? IN_PROGRESS : CANCELED,
      iteration: reached,
    };
  }
  if (!run.thrown)
    return { status: COMPLETED, iteration: run.items ?? reached };
  return {
    status: isThrownOut(ran, recorded, run) ? FAILED : COMPLETED_WITH_ERRORS,
    iteration: reached,
  };
};

/** What decides whether the recorded data shows how the loop ended. */
export const factsOf = (ran: Ran, recorded: Recorded, run: DrawnRun) => {
  const { status, tasks } = recorded.execution;
  const { failures } = recorded;
  const { all, main, ranIn } = ran;
  const members = run.members.filter((m) => tasks.includes(m.task));
  const reached = Math.max(...members.map((m) => m.pass));
  const lane = (task: any) => task.workflowTask.metadata.lane;
  const lastPass = members.filter((m) => m.pass === reached).map((m) => m.task);
  const failed = lastPass.filter((t) => failures.has(t));
  const { thrown } = run;
  const thrownBy = lastPass.filter(
    (t) =>
      thrown instanceof StepFailure &&
      t.workflowTask.taskReferenceName === thrown.ref,
  );
  const innerLoops = (task: any) => {
    const at = ranIn.get(task)!;
    return at.slice(at.findIndex((a) => run.runs.includes(a.run)) + 1);
  };
  // the tasks its lane made, in order: whether one after the loop is not of the loop
  const ofLane = all.filter((t) => tasks.includes(t) && lane(t) === run.lane);
  const inRun = (t: any) => ranIn.get(t)!.some((a) => run.runs.includes(a.run));
  const wentOn = ofLane.slice(ofLane.findLastIndex(inRun) + 1).length > 0;
  return {
    endOfSilentRun: !!run.endOfSilentRun,
    inMixedFork: !!run.inMixedFork,
    inLateFork: !!run.inLateFork,
    handled: !thrown,
    ownException: thrown instanceof OwnException,
    thrownOut: isThrownOut(ran, recorded, run),
    itemsLeft: run.items !== undefined && reached < run.items,
    failedInLane: failed.some((t) => lane(t) === run.lane),
    failedJoin: failed.some((t) => t.taskType === TaskType.JOIN),
    lastTaskFailed: failures.has(
      members
        .map((m) => m.task)
        .filter((t) => lane(t) === run.lane && !t.loopOverTask)
        .at(-1),
    ),
    /** The step whose failure ended the loop ran in its last pass, and in its lane. */
    thrownFromLastPass: thrownBy.length > 0,
    thrownFromLane: thrownBy.some((t) => lane(t) === run.lane),
    /** A loop in the pass went on after that failure. */
    innerLoopWentOn: thrownBy.some((t) =>
      innerLoops(t).some((a) =>
        a.run.members.some((m) => tasks.includes(m.task) && m.pass > a.pass),
      ),
    ),
    failedWorkflowLater: lastPass.some(
      (t) =>
        status === "FAILED" &&
        main.error instanceof StepFailure &&
        t.workflowTask.taskReferenceName === main.error.ref,
    ),
    nothingAfter: status !== "COMPLETED" && !wentOn,
  };
};

/**
 * Whether two runs in a row of a loop may be drawn as one: its lane made no task between them, and
 * the second does not start at a lower pass than the first ended at.
 */
export const mayBeDrawnAsOne = (
  { all }: Ran,
  { execution }: Recorded,
  first: LoopRun,
  second: LoopRun,
) => {
  const recorded = (run: LoopRun) =>
    run.members.filter((m) => execution.tasks.includes(m.task));
  const [a, b] = [recorded(first), recorded(second)];
  const ofLane = [...new Set([...all, ...b.map((m) => m.task)])].filter(
    (t) =>
      execution.tasks.includes(t) &&
      t.workflowTask.metadata.lane === first.lane,
  );
  const at = (m: { task: any }) => ofLane.indexOf(m.task);
  const between = ofLane.slice(
    Math.max(...a.map(at)) + 1,
    Math.min(...b.map(at).filter((i) => i >= 0)),
  );
  return between.length === 0 && b[0].pass >= a.at(-1)!.pass;
};
