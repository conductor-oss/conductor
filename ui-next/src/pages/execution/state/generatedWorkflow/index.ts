import { makeUpProgram, random, toJava } from "./program";
import { record } from "./record";
import { runProgram, type LoopRun } from "./run";
import { factsOf, mayBeDrawnAsOne } from "./truth";

export type { LoopRun } from "./run";
export { FAILED_STATUSES, type Facts } from "./truth";

/**
 * Generates a workflow from a seed. The same seed always gives the same workflow. For example:
 *
 * 1. `program.ts` makes up the code, at random: which statements it has, and which tasks can fail.
 *
 *        forEach("n1", 4 items, item -> {
 *            try { n2(); } catch (TaskFailure e) { n3(); throw e; }
 *        });
 *
 * 2. `run.ts` runs it, as the SDK and the server would. Here `n2` fails for item 2: `n3` runs, and
 *    the exception stops `n1` and fails the workflow.
 * 3. `record.ts` keeps what the server records, which has no task for `n1`: `n2`, `n2_2` (failed
 *    and caught), `n3`, `throw`. It can stop partway, to have loops that still run.
 * 4. `truth.ts` says what `n1` did, from the run in 2: `FAILED`, with 2 iterations.
 */
export const generateWorkflow = (seed: number) => {
  const r = random(seed);
  const program = makeUpProgram(r);
  const ran = runProgram(program, r);
  const recorded = record(ran, r);
  const { execution } = recorded;
  return {
    code: toJava(program),
    execution,
    allLoops: ran.main.runs,
    /** The runs of loops that have a recorded task: the page cannot draw the others. */
    loops: ran.main.runs.filter((run) =>
      run.members.some((m) => execution.tasks.includes(m.task)),
    ),
    factsOf: (runs: LoopRun[]) => factsOf(ran, recorded, runs),
    mayBeDrawnAsOne: (runs: LoopRun[]) =>
      runs
        .slice(1)
        .every((run, i) => mayBeDrawnAsOne(ran, recorded, runs[i], run)),
  };
};
