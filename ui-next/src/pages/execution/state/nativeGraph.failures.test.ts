import { describe, expect, it } from "vitest";
import { TaskStatus } from "types";
import { withNativeGraph } from "./nativeGraph";
import { failingProgram, type LoopRun } from "./nativeGraphFailures";

const { COMPLETED, COMPLETED_WITH_ERRORS, FAILED, IN_PROGRESS, CANCELED } =
  TaskStatus;

type Facts = ReturnType<ReturnType<typeof failingProgram>["factsOf"]>;

/**
 * The only loops that may be drawn as something they did not do: the execution's data is the same
 * as for one that did. 03-server-changes.md ("The entries do not always say how a run ended") has
 * the same list. A wrong drawing that is not here is a bug.
 */
const LIMITS: Record<string, (f: Facts, drawn: TaskStatus) => boolean> = {
  "stopped by an exception that is not a step's failure": (f, drawn) =>
    f.ownException && [COMPLETED, COMPLETED_WITH_ERRORS].includes(drawn),
  "handled a failure, and called nothing for the later items": (f, drawn) =>
    f.handled &&
    f.itemsLeft &&
    f.failedInLane &&
    drawn === COMPLETED_WITH_ERRORS,
  "handled the failure of its last task": (f, drawn) =>
    f.handled && f.lastTaskFailed && drawn === COMPLETED_WITH_ERRORS,
  "handled a failure in its last pass that the code threw after the loop": (
    f,
    drawn,
  ) => f.handled && f.failedWorkflowLater && drawn === FAILED,
  "undid a failure that was caught around it, with no items left or after a loop that went on":
    (f, drawn) =>
      !f.handled &&
      !f.thrownOut &&
      (f.thrownFromLane || f.failedJoin) &&
      !f.lastTaskFailed &&
      (!f.itemsLeft || f.innerLoopWentOn) &&
      drawn === COMPLETED,
  "stopped by a failure that is not of a step of its last pass": (f, drawn) =>
    !f.handled &&
    !f.ownException &&
    !f.thrownFromLastPass &&
    [COMPLETED, COMPLETED_WITH_ERRORS].includes(drawn),
  "stopped by the failure of an async lane, with no JOIN that shows it": (
    f,
    drawn,
  ) =>
    f.thrownFromLastPass &&
    !f.thrownFromLane &&
    !f.failedJoin &&
    !f.thrownOut &&
    drawn === COMPLETED,
  "stopped by a failure caught around it and thrown again at once": (
    f,
    drawn,
  ) =>
    f.thrownFromLastPass &&
    !f.thrownOut &&
    f.failedWorkflowLater &&
    drawn === FAILED,
  "ended with nothing after it that shows it": (f, drawn) =>
    f.nothingAfter && [IN_PROGRESS, CANCELED].includes(drawn),
};

const loopTaskOf = (shown: any, run: LoopRun, tasks: any[]) => {
  const byRef = new Map<string, any>(
    shown.tasks.map((t: any) => [t.referenceTaskName, t]),
  );
  const member = run.members
    .map((m) => m.task)
    .find((t) => tasks.includes(t) && !t.loopOverTask);
  const { loops } = member.workflowTask.metadata;
  let task = byRef.get(
    byRef.get(member.referenceTaskName).parentTaskReferenceName,
  );
  for (let i = loops.length - 1; i > loops.indexOf(run.name); i--) {
    task = byRef.get(task.parentTaskReferenceName);
  }
  return task;
};

describe("random programs whose steps fail", () => {
  // about a second; SEEDS=300000 runs more, and prints what was drawn
  const SEEDS = Number(process.env.SEEDS ?? 50000);

  it("are drawn as what each loop did, but for the limits in the spec", () => {
    const wrong: string[] = [];
    const seen = new Map<string, number>();
    const drawnAs = new Map<string, number>();
    const count = (map: Map<string, number>, key: string) =>
      map.set(key, (map.get(key) ?? 0) + 1);
    let right = 0;
    for (let seed = 1; seed <= SEEDS; seed++) {
      const { execution, runs, truthOf, factsOf } = failingProgram(seed);
      const shown = withNativeGraph(execution as any);
      runs.forEach((run) => {
        const { status, iteration } = loopTaskOf(shown, run, execution.tasks);
        const truth = truthOf(run);
        if (status === truth.status && iteration === truth.iteration) {
          right++;
          count(drawnAs, status);
          return;
        }
        const facts = factsOf(run);
        const limit = Object.keys(LIMITS).find((l) => LIMITS[l](facts, status));
        if (limit) {
          count(seen, limit);
          return;
        }
        wrong.push(
          `seed ${seed}, ${run.name}: drawn ${status}/${iteration}, ran ${truth.status}/${truth.iteration}`,
        );
      });
    }
    if (process.env.SEEDS) console.info(right, wrong.length, seen, drawnAs);
    expect(wrong).toEqual([]);
    // the programs are not trivial: each way to end is drawn, and the limits are the exception
    for (const status of [
      COMPLETED,
      COMPLETED_WITH_ERRORS,
      FAILED,
      IN_PROGRESS,
      CANCELED,
    ]) {
      expect(drawnAs.get(status)).toBeGreaterThan(SEEDS / 200);
    }
    const limited = [...seen.values()].reduce((a, b) => a + b, 0);
    expect(limited / right).toBeLessThan(0.04);
  }, 60_000);
});
