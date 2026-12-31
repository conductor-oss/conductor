import { describe, expect, it } from "vitest";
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
 * HOW A LOOP IS GENERATED. See `generateWorkflow`, which has an example. In short, it makes up code
 * with loops, runs it in a simulation of the SDK and the server, and gives two things:
 * - the execution, as the server records it: the input of `withNativeGraph`;
 * - what each loop did, which the simulation knows because it ran the loop: the expected result.
 *
 * THE OTHER TESTS of `withNativeGraph`:
 * - `nativeGraph.test.ts`: one small case for each rule, written by hand.
 * - `nativeGraph.recorded.test.ts`: executions of a real server. Few, but certain.
 * - `nativeGraph.random.test.ts`: workflows with no caught failure, and also how the page uses them.
 * This one finds combinations that nobody thought of.
 *
 * IT IS NOT FLAKY. The seeds are 1 to 50,000, so each run has the same workflows.
 *
 * WHEN IT FAILS, it prints the code and the tasks of the shortest workflow that is wrong. Work out
 * by hand what the loop did.
 * - If the expected result is right, `nativeGraph.ts` has a bug.
 * - If not, the simulation in `generatedWorkflow/` has one.
 * - If a real loop that did what is drawn has the same recorded data, no code can tell them apart.
 *   Only then, add it to KNOWN_WRONG_DRAWINGS, and to 03-server-changes.md.
 *
 * `SEED=123 pnpm vitest run nativeGraph.generated` prints one workflow, and `SEEDS=300000` tests more.
 */

const { COMPLETED, COMPLETED_WITH_ERRORS, IN_PROGRESS, CANCELED } = TaskStatus;
const LOOKS_ENDED = [COMPLETED, COMPLETED_WITH_ERRORS];

type KnownWrong = {
  /** How many of the loops are drawn wrong for this reason, the first that fits. */
  count: number;
  is: (
    loop: Facts,
    drawn: { status: TaskStatus; iteration: number },
  ) => boolean;
};
/**
 * The only loops that may be drawn as something they did not do: what is recorded of them is the
 * same as for a loop that did. 03-server-changes.md ("The entries do not always say how a run
 * ended") explains them.
 *
 * A `count` changed? The test prints a workflow for it. If you changed `nativeGraph.ts`, more loops
 * is a bug that this list hides, unless their data cannot say what they did. If you changed
 * `generatedWorkflow/`, other counts are normal.
 */
const SECOND_PART = "drawn as two loops, because its entries are not together";
const IN_MIXED_FORK =
  "has async branches of several passes in one fork, which has the number of the first pass";
const KNOWN_WRONG_DRAWINGS: Record<string, KnownWrong> = {
  [SECOND_PART]: {
    count: 56,
    is: (loop, drawn) =>
      loop.isSplit && !loop.endedByItself && LOOKS_ENDED.includes(drawn.status),
  },
  [IN_MIXED_FORK]: {
    count: 3405,
    is: (loop) => loop.inMixedFork,
  },
  "only started async branches, so the number of items is not recorded": {
    count: 109,
    is: (loop, drawn) =>
      loop.itemsNotRecorded &&
      loop.endedByItself &&
      loop.itemsLeft &&
      drawn.status === COMPLETED,
  },
  "ended, but nothing recorded says so yet": {
    count: 255,
    is: (loop, drawn) =>
      loop.endNotRecorded && drawn.status === loop.ifNotEnded,
  },
  "a doWhile stopped, and then ran again and called nothing: the end of that run is on its last task":
    {
      count: 41,
      is: (loop, drawn) =>
        loop.hasEndOfLaterRun &&
        !loop.endedByItself &&
        drawn.status === COMPLETED,
    },
  "stopped by an exception that is not a task's failure": {
    count: 443,
    is: (loop, drawn) =>
      loop.stoppedByOwnException && LOOKS_ENDED.includes(drawn.status),
  },
  "handled the failure of its last task": {
    count: 870,
    is: (loop, drawn) =>
      loop.endedByItself &&
      loop.isForEach &&
      loop.lastTaskFailed &&
      drawn.status === COMPLETED_WITH_ERRORS,
  },
  "handled a failure, and called nothing for the later items": {
    count: 228,
    is: (loop, drawn) =>
      loop.endedByItself &&
      loop.itemsLeft &&
      loop.ownTaskFailed &&
      drawn.status === COMPLETED_WITH_ERRORS,
  },
  "handled a failure in its last pass that the code threw after the loop": {
    count: 11,
    is: (loop, drawn) =>
      loop.endedByItself &&
      loop.workflowFailedByIt &&
      FAILED_STATUSES.includes(drawn.status),
  },
  "stopped by a failure that was caught around it, and then thrown again at once":
    {
      count: 9,
      is: (loop, drawn) =>
        loop.stoppedByTask &&
        !loop.failedWorkflow &&
        loop.workflowFailedByIt &&
        FAILED_STATUSES.includes(drawn.status),
    },
  "undid the failure that stopped it, and nothing shows that it stopped": {
    count: 441,
    is: (loop, drawn) =>
      loop.stoppedByTask &&
      !loop.failedWorkflow &&
      (loop.stoppedInOwnLane || loop.joinFailed) &&
      !loop.lastTaskFailed &&
      (!loop.itemsLeft || loop.innerLoopWentOn) &&
      drawn.status === COMPLETED,
  },
  "stopped by the failure of an async branch, with no JOIN that shows it": {
    count: 11,
    is: (loop, drawn) =>
      loop.stoppedByTask &&
      !loop.failedWorkflow &&
      loop.stoppedInLastPass &&
      !loop.stoppedInOwnLane &&
      !loop.joinFailed &&
      drawn.status === COMPLETED,
  },
  "failed by a loop the server runs in an async branch": {
    count: 165,
    is: (loop, drawn) =>
      loop.failedWorkflow &&
      loop.stoppedInLastPass &&
      !loop.stoppedInOwnLane &&
      LOOKS_ENDED.includes(drawn.status),
  },
  "stopped by the failure of a task that is not in its last pass": {
    count: 82,
    is: (loop, drawn) =>
      loop.stoppedByTask &&
      !loop.stoppedInLastPass &&
      LOOKS_ENDED.includes(drawn.status),
  },
};

/** The DO_WHILE task that `withNativeGraph` made for a run. */
const drawnLoopOf = (shown: any, run: LoopRun, recorded: any[]) => {
  const byRef = new Map<string, any>(
    shown.tasks.map((t: any) => [t.referenceTaskName, t]),
  );
  const { task } = run.members.find(
    (m) => recorded.includes(m.task) && !m.task.loopOverTask,
  )!;
  const { loops } = task.workflowTask.metadata;
  // from the task, out to the loop
  let ref = byRef.get(task.referenceTaskName).parentTaskReferenceName;
  for (let i = loops.length - 1; i > loops.indexOf(run.name); i--) {
    ref = byRef.get(ref).parentTaskReferenceName;
  }
  return byRef.get(ref);
};

const text = (loop: { status: TaskStatus; iteration: number }) =>
  `${loop.status} with ${loop.iteration} iterations`;

/** Draws the workflow of a seed. Returns the loops that are drawn right, and those that are not. */
const check = (seed: number) => {
  const workflow = generateWorkflow(seed);
  const { execution, loops } = workflow;
  const shown: any = withNativeGraph(execution as any);
  const right: TaskStatus[] = [];
  const wrong: { seed: number; size: number; reason?: string; what: string }[] =
    [];
  const add = (what: string, reason?: string) =>
    wrong.push({ seed, size: workflow.code.length, reason, what });

  // most often one run is one drawn loop, but runs in a plain `for` can be drawn as one
  const runsOf = new Map<any, LoopRun[]>();
  loops.forEach((run) => {
    const drawn = drawnLoopOf(shown, run, execution.tasks);
    runsOf.set(drawn, [...(runsOf.get(drawn) ?? []), run]);
  });
  runsOf.forEach((runs, drawn) => {
    const facts = workflow.factsOf(runs);
    if (!workflow.mayBeDrawnAsOne(runs)) {
      add(
        `${runs.length} runs of ${runs[0].name} are drawn as one`,
        facts.inMixedFork ? IN_MIXED_FORK : undefined,
      );
    } else if (text(drawn) === text(facts.did)) {
      right.push(drawn.status);
    } else {
      add(
        `${drawn.referenceTaskName} is drawn as ${text(drawn)}, but it was ${text(facts.did)}`,
        Object.keys(KNOWN_WRONG_DRAWINGS).find((reason) =>
          KNOWN_WRONG_DRAWINGS[reason].is(facts, drawn),
        ),
      );
    }
  });
  shown.tasks
    .filter((t: any) => t.taskId.startsWith("native-loop:") && !runsOf.has(t))
    .forEach((drawn: any) => {
      const ran = workflow.allLoops.filter(
        (run) => run.name === drawn.taskDefName,
      );
      add(
        `${drawn.referenceTaskName} is drawn, but no such loop ran`,
        (ran.some((run) => run.inMixedFork) && IN_MIXED_FORK) ||
          (ran.some((run) => run.isSplit) && SECOND_PART) ||
          undefined,
      );
    });
  const drawnAsOne = [...runsOf.values()].filter((runs) => runs.length > 1);
  return { right, wrong, drawnAsOne: drawnAsOne.length };
};
type Wrong = ReturnType<typeof check>["wrong"][number];

/** The code of a workflow, and the tasks that the server recorded, to see why a drawing is wrong. */
const explain = (seed: number, what: string[]) => {
  const { code, execution } = generateWorkflow(seed);
  const tasks = execution.tasks.map((t: any) => {
    const { lane, loops = [], passes = [] } = t.workflowTask.metadata;
    const at = loops.map((l: string, i: number) => `${l} pass ${passes[i]}`);
    return `  ${[t.referenceTaskName, t.status, lane, ...at].join(", ")}`;
  });
  return [
    `SEED=${seed}`,
    ...what,
    `\nThe code:\n${code}`,
    `\nThe execution is ${execution.status}. Its tasks:`,
    ...tasks,
  ].join("\n");
};
const explainShortest = (wrong: Wrong[]) => {
  const { seed, what } = wrong.reduce((a, b) => (b.size < a.size ? b : a));
  return explain(seed, [what]);
};

const SEEDS = Number(process.env.SEEDS || 50_000);

describe("loops of generated workflows whose tasks fail", () => {
  const right = new Map<TaskStatus, number>();
  const wrong: Wrong[] = [];
  let drawnAsOne = 0;

  it.runIf(process.env.SEED)("shows the workflow of one seed", () => {
    const seed = Number(process.env.SEED);
    console.log(
      explain(
        seed,
        check(seed).wrong.map((w) => `${w.what} (${w.reason ?? "a bug"})`),
      ),
    );
    expect(check(seed).wrong.filter((w) => !w.reason)).toEqual([]);
  });

  it("are drawn as what they did", () => {
    for (let seed = 1; seed <= SEEDS; seed++) {
      const checked = check(seed);
      checked.right.forEach((s) => right.set(s, (right.get(s) ?? 0) + 1));
      wrong.push(...checked.wrong);
      drawnAsOne += checked.drawnAsOne;
    }
    const bugs = wrong.filter((w) => !w.reason);
    const report =
      bugs.length > 0 &&
      `${bugs.length} loops are drawn wrong. The shortest one:\n\n${explainShortest(bugs)}\n`;
    expect(report || "").toBe("");
  }, 60_000);

  it("are drawn wrong only as often as is known", () => {
    if (SEEDS !== 50_000) return;
    const counts: Record<string, number> = {};
    const expected: Record<string, number> = {};
    const examples: string[] = [];
    Object.entries(KNOWN_WRONG_DRAWINGS).forEach(([reason, { count }]) => {
      const found = wrong.filter((w) => w.reason === reason);
      counts[reason] = found.length;
      expected[reason] = count;
      if (found.length !== count && found.length > 0) {
        examples.push(`${reason}\n${explainShortest(found)}`);
      }
    });
    expect(examples.join("\n\n")).toBe("");
    expect(counts).toEqual(expected);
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
