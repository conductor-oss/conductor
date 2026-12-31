import { describe, expect, it } from "vitest";
import { TaskStatus } from "types";
import { withNativeGraph } from "./nativeGraph";
import {
  generateWorkflow,
  type Facts,
  type LoopRun,
} from "./generatedWorkflow";

const { COMPLETED, COMPLETED_WITH_ERRORS, FAILED, IN_PROGRESS, CANCELED } =
  TaskStatus;

/**
 * Generates 50,000 workflows whose steps fail, and checks that the page draws each loop as what it
 * did. A seed always gives the same workflow, so the test has the same cases on each run.
 *
 * For example, a seed may give this workflow:
 *
 *     forEach("n1", 4 items, item -> {
 *         try { n2(); } catch (TaskFailure e) { n3(); throw e; }
 *     });
 *
 * 1. generateWorkflow runs it. Here, `n2` fails for item 2, so `n1` is FAILED, with 2 iterations.
 * 2. It returns the tasks that the server records: n2, n2_2 (failed and caught), n3, throw.
 * 3. withNativeGraph draws `n1` from those tasks only, and must get FAILED, with 2 iterations.
 */

/**
 * The only loops that may be drawn as something they did not do: the execution's data is the same
 * as for one that did. 03-server-changes.md ("The entries do not always say how a run ended") has
 * the same list. A wrong drawing that is not here is a bug.
 */
const KNOWN_WRONG_DRAWINGS: Record<
  string,
  (f: Facts, drawn: TaskStatus) => boolean
> = {
  "stopped, and then ran again and called nothing, so the end of that run is on its last task":
    (f, drawn) => f.endOfSilentRun && !f.handled && drawn === COMPLETED,
  "started async branches in several passes, which the SDK put in one fork": (
    f,
  ) => f.inMixedFork,
  "ended before the SDK made the fork of its branches, so the items are not known":
    (f, drawn) => f.inLateFork && f.handled && drawn === COMPLETED,
  "failed by a loop the server runs, in an async branch that the body joined": (
    f,
    drawn,
  ) =>
    f.thrownOut &&
    !f.thrownFromLane &&
    [COMPLETED, COMPLETED_WITH_ERRORS].includes(drawn),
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

/** How many loops of the 50,000 workflows are drawn wrong, all of them as listed above. */
const KNOWN_WRONG = 2116;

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

/** The workflow as code, with the tasks the server recorded, to see why a drawing is wrong. */
const explain = (seed: number) => {
  const { code, execution } = generateWorkflow(seed);
  const tasks = execution.tasks.map((t: any) => {
    const { loops = [], passes = [] } = t.workflowTask.metadata;
    const at = loops.map((l: string, i: number) => `${l} ${passes[i]}`);
    return `${t.referenceTaskName} ${t.status} ${at.join(", ")}`.trim();
  });
  return `${code}\n\n${execution.status}:\n${tasks.join("\n")}`;
};

describe("generated workflows whose steps fail", () => {
  // about two seconds; SEEDS=300000 runs more
  const SEEDS = Number(process.env.SEEDS ?? 50000);

  it("are drawn as what each loop did, but for the known wrong drawings", () => {
    const bugs: { seed: number; bug: string }[] = [];
    const drawnRight = new Map<TaskStatus, number>();
    let right = 0;
    let knownWrong = 0;
    let drawnAsOne = 0;

    for (let seed = 1; seed <= SEEDS; seed++) {
      const workflow = generateWorkflow(seed);
      const { execution, loops } = workflow;
      const shown = withNativeGraph(execution as any);
      // the runs that each drawn loop shows: a loop in a plain `for` can have several drawn as one
      const runsOf = new Map<any, LoopRun[]>();
      loops.forEach((loop) => {
        const drawn = loopTaskOf(shown, loop, execution.tasks);
        runsOf.set(drawn, [...(runsOf.get(drawn) ?? []), loop]);
      });
      runsOf.forEach((runs, drawn) => {
        const { name } = runs[0];
        const facts = workflow.factsOf(runs);
        if (runs.length > 1) {
          if (workflow.mayBeDrawnAsOne(runs)) drawnAsOne++;
          else if (!facts.inMixedFork && !facts.inLateFork) {
            bugs.push({
              seed,
              bug: `seed ${seed}: ${runs.length} runs of ${name} are drawn as one`,
            });
            return;
          }
        }
        const real = workflow.whatReallyHappened(runs);
        if (
          drawn.status === real.status &&
          drawn.iteration === real.iteration
        ) {
          right++;
          drawnRight.set(real.status, (drawnRight.get(real.status) ?? 0) + 1);
          return;
        }
        if (
          Object.values(KNOWN_WRONG_DRAWINGS).some((known) =>
            known(facts, drawn.status),
          )
        ) {
          knownWrong++;
          return;
        }
        bugs.push({
          seed,
          bug: `seed ${seed}: ${name} is drawn ${drawn.status} with ${drawn.iteration} iterations, but it was ${real.status} with ${real.iteration}`,
        });
      });
    }

    const report = bugs.slice(0, 10).map((b) => b.bug);
    // the shortest one is the easiest to read
    const [shortest] = bugs
      .map((b) => `\nseed ${b.seed}:\n${explain(b.seed)}`)
      .sort((x, y) => x.length - y.length);
    if (shortest) report.push(shortest);
    expect(report.join("\n"), `${bugs.length} loops are drawn wrong`).toBe("");

    // the test proves little if the workflows are too simple, or if most loops are known wrong
    for (const status of [
      COMPLETED,
      COMPLETED_WITH_ERRORS,
      FAILED,
      IN_PROGRESS,
      CANCELED,
    ]) {
      expect(drawnRight.get(status)).toBeGreaterThan(SEEDS / 200);
    }
    expect(drawnAsOne).toBeGreaterThan(SEEDS / 200);
    expect(knownWrong / right).toBeLessThan(0.05);
    // the workflows are the same on each run, so a higher number means that a change draws more
    // loops wrong; set a new number when the generated workflows change, or when it goes down
    expect(knownWrong).toBe(SEEDS === 50000 ? KNOWN_WRONG : knownWrong);
  }, 60_000);
});
