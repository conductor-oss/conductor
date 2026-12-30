import { makeUpProgram, random, toJava } from "./program";
import { record } from "./record";
import { runProgram, type LoopRun } from "./run";
import { factsOf, whatReallyHappened } from "./truth";

export type { LoopRun } from "./run";
export type Facts = ReturnType<typeof factsOf>;

/** A made-up workflow, what the server would record of its run, and what its loops really did. */
export const generateWorkflow = (seed: number) => {
  const r = random(seed);
  const program = makeUpProgram(r);
  const ran = runProgram(program, r);
  const recorded = record(ran, r);
  const { execution } = recorded;
  return {
    code: toJava(program),
    execution,
    /** The loops with a recorded task: the others are not drawn. */
    loops: ran.runs.filter((run) =>
      run.members.some((m) => execution.tasks.includes(m.task)),
    ),
    whatReallyHappened: (run: LoopRun) =>
      whatReallyHappened(ran, recorded, run),
    factsOf: (run: LoopRun) => factsOf(ran, recorded, run),
  };
};
