import { writeFileSync } from "fs";
import { beforeAll, describe, expect, it } from "vitest";
import { TaskStatus } from "types";
import { withNativeGraph } from "./nativeGraph";
import {
  FAILED_STATUSES,
  generateWorkflow,
  type Facts,
  type LoopRun,
} from "./generatedWorkflow";

/**
 * WHAT IT TESTS. The server has no task for a loop in the code of a workflow. `withNativeGraph`
 * works out the status and the iterations of the loop from the tasks that ran in it. This test
 * generates 50,000 workflows whose tasks fail in many ways, and compares each loop that
 * `withNativeGraph` draws with what the loop did.
 *
 * WORDS. A pass is one iteration of a loop. A run is the loop from its first pass to its end: a loop
 * in another loop has a run for each pass of it. A lane is the main code, or one `async` branch.
 *
 * HOW A LOOP IS GENERATED. `generateWorkflow` has an example. It makes up code at random, from
 * `forEach`, `doWhile`, `for`, `switchOn`, `try`/`catch`, `async`/`join`, `throw` and calls of tasks,
 * nested in each other. It runs the code in a simulation of the SDK and the server, and gives:
 * - the execution, as the server records it: the input of `withNativeGraph`;
 * - each run of a loop, and what ended it: the simulation knows, because it ran the loop.
 *
 * THE EXPECTED RESULT (`did` in `truth.ts`) comes from that run. The first of these that is true:
 * 1. A task in the loop is in progress: IN_PROGRESS.
 * 2. An exception stopped the loop and failed the workflow, with no call in between: FAILED, or the
 *    failed status of the task.
 * 3. The loop did not end: the failed status of a task in it, else IN_PROGRESS, or CANCELED when the
 *    workflow was stopped.
 * 4. An `async` branch of it was canceled: CANCELED.
 * 5. Another exception stopped the loop: COMPLETED_WITH_ERRORS.
 * 6. It ended by itself: COMPLETED, and a `forEach` has an iteration for each item.
 * In all other cases, the iterations are the last pass that has a task.
 *
 * THE OTHER TESTS of `withNativeGraph`:
 * - `nativeGraph.test.ts`: one small case for each rule, written by hand.
 * - `nativeGraph.recorded.test.ts`: executions of a real server. Few, but certain.
 * - `nativeGraph.random.test.ts`: workflows with no caught failure, and also how the page uses them.
 * This one finds combinations that nobody thought of.
 *
 * IT IS NOT FLAKY. The seeds are 1 to 50,000, so each run has the same workflows.
 *
 * WHEN A LOOP IS DRAWN WRONG, the test prints the shortest workflow that has one. Work out by hand
 * what the loop did.
 * - If the expected result is right, `nativeGraph.ts` has a bug.
 * - If not, the simulation in `generatedWorkflow/` has one.
 * - If the recorded data does not show what the loop did, add it to KNOWN_WRONG_DRAWINGS, and to
 *   03-server-changes.md. First look for a sign that no loop that did what is drawn has.
 *
 * WHEN ONLY A COUNT CHANGES, some loops are now right, or wrong, for a reason in that list. Run
 * `LIST=before.txt pnpm vitest run nativeGraph.generated` without your change, and with
 * `LIST=after.txt` with it, and compare the two files. If you changed `nativeGraph.ts`, a higher
 * count is a bug, unless the recorded data does not show what those loops did. If you changed `generatedWorkflow/`,
 * other counts are normal. If the change is right, write the new counts in KNOWN_WRONG_DRAWINGS, and
 * remove a reason that has none.
 *
 * `SEED=123 pnpm vitest run nativeGraph.generated` prints one workflow. `SEEDS=300000` tests more.
 */

const { COMPLETED, COMPLETED_WITH_ERRORS, IN_PROGRESS, CANCELED } = TaskStatus;
const LOOKS_ENDED = [COMPLETED, COMPLETED_WITH_ERRORS];

type Drawn = { status: TaskStatus; iteration: number };
type KnownWrong = {
  /** Code that has such a loop. `charge` fails, and `saved` is a variable. */
  example: string;
  /** How many loops of the 50,000 workflows this is the first reason for. */
  count: number;
  is: (loop: Facts, drawn: Drawn) => boolean;
};
const TWO_PARTS = "is drawn as two loops: its entries are not together";
const MIXED_FORK =
  "has async branches of several passes in one fork, which has the pass of the first";

/**
 * The only loops that may be drawn as something they did not do. 03-server-changes.md ("The entries
 * do not always say how a run ended") explains them.
 */
const KNOWN_WRONG_DRAWINGS: Record<string, KnownWrong> = {
  // The recorded data shows what these did, but `nativeGraph.ts` does not use it yet. A fix
  // changes the counts.
  "CAN BE FIXED: is drawn with fewer passes than its tasks have": {
    example: `forEach("n", items, i -> async(() -> step(i)));`,
    count: 1109,
    is: (loop, drawn) => drawn.iteration < loop.lastPass,
  },
  "CAN BE FIXED: a doWhile stopped, so its last pass has no condition": {
    example: `try { doWhile("n", () -> { try { charge(); } catch (TaskFailure e) { undo(); throw e; } }, …); } catch (TaskFailure e) { }`,
    count: 507,
    is: (loop, drawn) =>
      loop.lastPassHasNoCondition &&
      !loop.endedByItself &&
      // the page does use the failure of the last task
      (loop.lastTaskFailed
        ? drawn.status === COMPLETED_WITH_ERRORS
        : LOOKS_ENDED.includes(drawn.status)),
  },
  "CAN BE FIXED: runs with other numbers of items are drawn as one": {
    example: `for (Region r : regions) forEach("n", r.stores(), s -> { if (s.isOpen()) step(s); });`,
    count: 151,
    is: (loop) => loop.hasSeveralNumbersOfItems,
  },
  "CAN BE FIXED: failed, but is drawn as canceled, as an async branch of it is":
    {
      example: `forEach("n", items, i -> { async(() -> slowStep(i)); try { charge(i); } catch (TaskFailure e) { undo(i); throw e; } });`,
      count: 21,
      is: (loop, drawn) =>
        loop.failedWorkflow && !loop.inMixedFork && drawn.status === CANCELED,
    },
  "CAN BE FIXED: is drawn as failed, but its lane made a call after it": {
    example: `join(async(() -> { try { forEach("n", items, i -> charge(i)); } catch (TaskFailure e) { undo(); throw e; } }));`,
    count: 45,
    is: (loop, drawn) =>
      loop.laneMadeCallAfter &&
      !loop.failedWorkflow &&
      !loop.inMixedFork &&
      FAILED_STATUSES.includes(drawn.status),
  },

  "CAN BE FIXED: ended, and the mark of the end of its lane is on a task before it":
    {
      example: `async(() -> { step(); forEach("n", items, i -> notify(i)); }); slowStep();`,
      count: 89,
      is: (loop, drawn) =>
        loop.endNotRecorded &&
        loop.laneAndTasksAreDone &&
        drawn.status === loop.ifNotEnded,
    },

  // We know no sign in the recorded data that shows what these did.
  [TWO_PARTS]: {
    example: `try { forEach("n", items, i -> { step(i); throw new IllegalStateException(); }); } catch (Exception e) { undo(); throw e; }`,
    count: 50,
    is: (loop, drawn) => loop.isSplit && LOOKS_ENDED.includes(drawn.status),
  },
  // for about 1 in 10 of these there is one: the run has tasks of several passes of a loop around it
  [MIXED_FORK]: {
    example: `forEach("n", items, i -> forEach("inner", lines, j -> async(() -> step(j))));`,
    count: 1411,
    is: (loop) => loop.inMixedFork,
  },
  "only its async branches have tasks, and they do not have its number of items":
    {
      example: `forEach("n", items, i -> { if (i == 1) async(() -> step(i)); });`,
      count: 83,
      is: (loop, drawn) =>
        loop.itemsNotRecorded &&
        loop.did.status === COMPLETED &&
        drawn.status === COMPLETED,
    },
  "ended, but nothing after it is recorded yet": {
    example: `async(() -> slowStep()); forEach("n", items, i -> notify(i)); // notify is not waited for`,
    count: 193,
    is: (loop, drawn) =>
      loop.endNotRecorded && drawn.status === loop.ifNotEnded,
  },
  "a doWhile stopped, then ran again and called nothing: that end is on its last task":
    {
      example: `for (int k : List.of(1, 2)) try { doWhile("n", () -> { if (k == 1) charge(); }, …); } catch (TaskFailure e) { }`,
      count: 27,
      is: (loop, drawn) =>
        loop.hasEndOfLaterRun &&
        !loop.endedByItself &&
        drawn.status === COMPLETED,
    },
  "stopped by an exception that is not a task's failure": {
    example: `try { forEach("n", items, i -> { step(i); throw new IllegalStateException(); }); } catch (Exception e) { }`,
    count: 324,
    is: (loop, drawn) =>
      loop.stoppedByOwnException && LOOKS_ENDED.includes(drawn.status),
  },
  "handled the failure of its last task": {
    example: `forEach("n", items, i -> { try { charge(i); } catch (TaskFailure e) { } });`,
    count: 782,
    is: (loop, drawn) =>
      loop.endedByItself &&
      loop.isForEach &&
      loop.lastTaskFailed &&
      drawn.status === COMPLETED_WITH_ERRORS,
  },
  "handled a failure, and called nothing for the later items": {
    example: `forEach("n", items, i -> { if (i > 1) return; try { charge(i); } catch (TaskFailure e) { undo(i); } });`,
    count: 124,
    is: (loop, drawn) =>
      loop.endedByItself &&
      loop.itemsLeft &&
      loop.ownTaskFailed &&
      drawn.status === COMPLETED_WITH_ERRORS,
  },
  "handled a failure that the code threw after it": {
    example: `forEach("n", items, i -> { try { charge(i); } catch (TaskFailure e) { saved = e; } }); throw saved;`,
    count: 27,
    is: (loop, drawn) =>
      loop.endedByItself &&
      loop.workflowFailedByIt &&
      FAILED_STATUSES.includes(drawn.status),
  },
  "stopped by a failure that the code threw again after a join that is not recorded":
    {
      example: `var f = async(() -> 1); try { forEach("n", items, i -> charge(i)); } catch (TaskFailure e) { join(f); throw e; }`,
      count: 8,
      is: (loop, drawn) =>
        loop.stoppedByTask &&
        !loop.failedWorkflow &&
        loop.workflowFailedByIt &&
        FAILED_STATUSES.includes(drawn.status),
    },
  "stopped by a failure, after a call that undid it": {
    example: `try { forEach("n", items, i -> { try { charge(i); } catch (TaskFailure e) { undo(i); throw e; } }); } catch (TaskFailure e) { }`,
    count: 287,
    is: (loop, drawn) =>
      loop.stoppedByTask &&
      !loop.failedWorkflow &&
      (loop.stoppedInOwnLane || loop.joinFailed) &&
      !loop.lastTaskFailed &&
      (!loop.itemsLeft || loop.innerLoopWentOn) &&
      drawn.status === COMPLETED,
  },
  "stopped by the failure of an async branch, with no JOIN that shows it": {
    example: `try { forEach("n", items, i -> { var f = async(() -> charge(i)); slowStep(i); join(f); }); } catch (TaskFailure e) { }`,
    count: 9,
    is: (loop, drawn) =>
      loop.stoppedByTask &&
      !loop.failedWorkflow &&
      loop.stoppedInLastPass &&
      !loop.stoppedInOwnLane &&
      !loop.joinFailed &&
      drawn.status === COMPLETED,
  },
  "failed by an async branch, in a way that its JOIN does not show": {
    example: `forEach("n", items, i -> join(async(() -> forEach("inner", lines, tasks::charge))));`,
    count: 107,
    is: (loop, drawn) =>
      loop.failedWorkflow &&
      loop.stoppedInLastPass &&
      !loop.stoppedInOwnLane &&
      LOOKS_ENDED.includes(drawn.status),
  },
  "stopped by the failure of a task that is not in its last pass": {
    example: `var f = async(() -> charge()); try { forEach("n", items, i -> { step(i); join(f); }); } catch (TaskFailure e) { }`,
    count: 42,
    is: (loop, drawn) =>
      loop.stoppedByTask &&
      !loop.stoppedInLastPass &&
      LOOKS_ENDED.includes(drawn.status),
  },
};

/** The DO_WHILE task that `withNativeGraph` made for a run. */
const drawnLoopOf = (shown: any, run: LoopRun, tasks: any[]) => {
  const byRef = new Map<string, any>(
    shown.tasks.map((t: any) => [t.referenceTaskName, t]),
  );
  const { task } = run.members.find(
    (m) => tasks.includes(m.task) && !m.task.loopOverTask,
  )!;
  const { loops } = task.workflowTask.metadata;
  // from the task, out to the loop
  let ref = byRef.get(task.referenceTaskName).parentTaskReferenceName;
  for (let i = loops.length - 1; i > loops.indexOf(run.name); i--) {
    ref = byRef.get(ref).parentTaskReferenceName;
  }
  return byRef.get(ref);
};

const resultOf = (loop: Drawn) =>
  `${loop.status} with ${loop.iteration} iterations`;

type Wrong = { seed: number; size: number; reason?: string; what: string };

/** Draws a workflow, and compares its loops with what they did. */
const compare = (seed: number) => {
  const workflow = generateWorkflow(seed);
  const { execution, recordedRuns, allRuns } = workflow;
  const shown: any = withNativeGraph(execution as any);
  const right: { status: TaskStatus; what: string }[] = [];
  const wrong: Wrong[] = [];
  const addWrong = (what: string, reason?: string) =>
    wrong.push({ seed, size: workflow.code.length, reason, what });

  // most often one run is one drawn loop, but runs in a plain `for` can be drawn as one
  const runsOf = new Map<any, LoopRun[]>();
  recordedRuns.forEach((run) => {
    const drawn = drawnLoopOf(shown, run, execution.tasks);
    runsOf.set(drawn, [...(runsOf.get(drawn) ?? []), run]);
  });
  runsOf.forEach((runs, drawn) => {
    const loop = workflow.factsOf(runs);
    const name = drawn.referenceTaskName;
    if (!workflow.mayBeDrawnAsOne(runs)) {
      addWrong(
        `${name} is drawn as one loop, but ${runs.length} runs of it are not together`,
        loop.inMixedFork ? MIXED_FORK : undefined,
      );
    } else if (resultOf(drawn) === resultOf(loop.did)) {
      right.push({
        status: drawn.status,
        what: `${name} is right: ${resultOf(drawn)}`,
      });
    } else {
      addWrong(
        `${name} is drawn as ${resultOf(drawn)}, but it was ${resultOf(loop.did)}`,
        Object.keys(KNOWN_WRONG_DRAWINGS).find((reason) =>
          KNOWN_WRONG_DRAWINGS[reason].is(loop, drawn),
        ),
      );
    }
  });
  shown.tasks
    .filter((t: any) => t.taskId.startsWith("native-loop:") && !runsOf.has(t))
    .forEach((drawn: any) => {
      const ran = allRuns.filter((run) => run.name === drawn.taskDefName);
      addWrong(
        `${drawn.referenceTaskName} is drawn, but no such loop ran`,
        (ran.some((run) => run.inMixedFork) && MIXED_FORK) ||
          (ran.some((run) => run.isSplit) && TWO_PARTS) ||
          undefined,
      );
    });
  const drawnAsOne = [...runsOf.values()].filter((runs) => runs.length > 1);
  return { right, wrong, drawnAsOne: drawnAsOne.length };
};

/** The code of a workflow, and what the server recorded, to see why a drawing is wrong. */
const explain = (seed: number, what: string[]) => {
  const { code, execution } = generateWorkflow(seed);
  const tasks = execution.tasks.map((t: any) => {
    const { metadata, inputParameters } = t.workflowTask;
    const { lane, loops = [], passes = [], loopItems = {} } = metadata;
    const at = loops.map(
      (loop: string, i: number) =>
        `${loop} pass ${passes[i]}${loopItems[loop] ? ` of ${loopItems[loop]}` : ""}`,
    );
    const { recorded = {}, done } = t.continuation ?? {};
    const more = [
      t.outputData["conductor.failedStatus"],
      t.reasonForIncompletion,
      inputParameters?.terminationReason,
      ...Object.entries<any>(recorded).map(([k, v]) => `${k}: ${v.value}`),
      done && "its lane is done",
    ].filter(Boolean);
    return `  ${[t.referenceTaskName, t.status, lane, ...at].join(", ")}${more.length > 0 ? ` (${more.join("; ")})` : ""}`;
  });
  return [
    `SEED=${seed}`,
    ...what,
    `\nThe code (the tasks below show what "sometimes" and "may fail" did):\n${code}`,
    `\nThe execution is ${execution.status}. Its tasks:`,
    ...tasks,
  ].join("\n");
};
const explainShortest = (wrong: Wrong[]) => {
  const { seed, what } = wrong.reduce((a, b) => (b.size < a.size ? b : a));
  return explain(seed, [what]);
};

const { SEED, LIST } = process.env;
const SEEDS = Number(process.env.SEEDS || 50_000);

describe.runIf(SEED)("the workflow of one seed", () => {
  it("is drawn as what it did", () => {
    const { right, wrong } = compare(Number(SEED));
    const what = wrong.map((w) => `${w.what} (${w.reason ?? "a bug"})`);
    const lines = [...right.map((r) => r.what), ...what];
    // vitest hides the console of a test that passes, when an AI agent runs it
    process.stdout.write(`${explain(Number(SEED), lines)}\n`);
    expect(wrong.filter((w) => !w.reason)).toEqual([]);
  });
});

describe.skipIf(SEED)("loops of generated workflows whose tasks fail", () => {
  const right = new Map<TaskStatus, number>();
  const wrong: Wrong[] = [];
  let drawnAsOne = 0;

  beforeAll(() => {
    for (let seed = 1; seed <= SEEDS; seed++) {
      let compared: ReturnType<typeof compare>;
      try {
        compared = compare(seed);
      } catch (e) {
        throw new Error(explain(seed, [`This fails: ${e}`]), { cause: e });
      }
      compared.right.forEach(({ status }) =>
        right.set(status, (right.get(status) ?? 0) + 1),
      );
      wrong.push(...compared.wrong);
      drawnAsOne += compared.drawnAsOne;
    }
    if (LIST) {
      const lines = wrong.map((w) => `SEED=${w.seed} ${w.what} (${w.reason})`);
      writeFileSync(LIST, lines.join("\n"));
    }
  }, 60_000);

  it("are drawn as what they did", () => {
    const bugs = wrong.filter((w) => !w.reason);
    const report =
      bugs.length > 0
        ? `${bugs.length} loops are drawn wrong. The shortest workflow:\n\n${explainShortest(bugs)}\n`
        : "";
    expect(report).toBe("");
  });

  it.runIf(SEEDS === 50_000)("are drawn wrong as often as is known", () => {
    const known = Object.entries(KNOWN_WRONG_DRAWINGS);
    const counts = known.map(([reason]) => [
      reason,
      wrong.filter((w) => w.reason === reason).length,
    ]);
    expect(Object.fromEntries(counts)).toEqual(
      Object.fromEntries(known.map(([reason, { count }]) => [reason, count])),
    );
  });

  it("have every status, and runs that are drawn as one", () => {
    const found = [
      COMPLETED,
      COMPLETED_WITH_ERRORS,
      IN_PROGRESS,
      CANCELED,
      ...FAILED_STATUSES,
    ].map((status) => right.get(status) ?? 0);
    expect(Math.min(...found, drawnAsOne)).toBeGreaterThan(SEEDS / 100);
  });
});
