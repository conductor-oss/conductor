import { TaskStatus, TaskType } from "types";
import type { Step } from "./program";

/**
 * Step 2: run the program, as the SDK and the server would. A real `try`/`catch` takes the
 * failures through the loops, so each loop knows what ended it.
 */

const { COMPLETED, COMPLETED_WITH_ERRORS, FAILED } = TaskStatus;

/** A task's failure, as the SDK throws it to the code. */
export class StepFailure {
  constructor(readonly ref: string) {}
}
/** Any other exception. `at` is where it was thrown, when its stack shows the loops. */
export class OwnException {
  constructor(readonly at?: Around) {}
}

/** One run of a loop of the code, and how it really ended. */
export type LoopRun = {
  name: string;
  items?: number;
  lane: string;
  members: { task: any; pass: number }[];
  endedAt: number;
  /** What ended it before its last pass was done. */
  thrown?: StepFailure | OwnException;
  /** The steps its lane had made when it ended. */
  stepsAtEnd: number;
  /** Whether a later run of it called nothing, and recorded its own end on the last task of this. */
  endOfSilentRun?: boolean;
  /** Whether a fork holds its branches of several passes: the entries give the first pass only. */
  inMixedFork?: boolean;
  /** Whether a fork of its branches was made after it ended: its entry has no `loopItems`. */
  inLateFork?: boolean;
};
/**
 * Runs of a loop that are drawn as one, because the entries do not say where the second starts.
 * It ended as the last of them did.
 */
export type DrawnRun = LoopRun & { runs: LoopRun[] };
export const asOne = (runs: LoopRun[]): DrawnRun => ({
  ...runs.at(-1)!,
  runs,
  members: runs.flatMap((run) => run.members),
  inMixedFork: runs.some((run) => run.inMixedFork),
  inLateFork: runs.some((run) => run.inLateFork),
});
export type Around = { run: LoopRun; pass: number }[];
export type Lane = {
  id: string;
  clock: number;
  end: number;
  last?: any;
  error?: StepFailure | OwnException;
  /** The failure it was handed last, and the steps it had made then. */
  handed?: StepFailure;
  steps: number;
  stepsWhenHanded: number;
};

/** An async branch: it runs when its fork is made. */
type Branch = { steps: Step[]; at: Around; lane?: Lane };

const MOST_TASKS = 80;

export const runProgram = (program: Step[], r: () => number) => {
  const took = () => 0.1 + r();

  const used = new Set<string>();
  const refOf = (name: string) => {
    let ref = name;
    for (let n = 2; used.has(ref); n++) ref = `${name}_${n}`;
    used.add(ref);
    return ref;
  };
  const all: any[] = [];
  const lanes: Lane[] = [];
  const runs: LoopRun[] = [];
  // what the server does not record: when each entry and task was made, and ended
  const madeAt = new Map<any, number>();
  const endOf = new Map<any, number>();
  const ranIn = new Map<any, Around>();
  let forks = 0;
  let saved: StepFailure | undefined;
  const notJoined: { branch: Branch; by: string }[] = [];

  const runLane = (
    id: string,
    steps: Step[],
    around: Around,
    start: number,
    out: any[],
  ): Lane => {
    const lane: Lane = {
      id,
      clock: start,
      end: start,
      steps: 0,
      stepsWhenHanded: -1,
    };

    // branches started with no step in between: the SDK puts them in one fork
    let pending: Branch[] = [];

    const metadata = (at: Around, now: Around) => {
      // the items are known to the lane that runs the loop only, and while the loop runs
      const own = at.filter(
        (a) =>
          a.run.items &&
          a.run.lane === id &&
          now.some(({ run }) => run === a.run),
      );
      return {
        lane: id,
        ...(at.length > 0 && {
          loops: at.map((a) => a.run.name),
          passes: at.map((a) => a.pass),
        }),
        ...(own.length > 0 && {
          loopItems: Object.fromEntries(
            own.map((a) => [a.run.name, a.run.items]),
          ),
        }),
      };
    };
    const enter = (
      name: string,
      type: string,
      at: Around,
      more: any = {},
      now = at,
    ) => {
      const entry = {
        name,
        taskReferenceName: refOf(name),
        type,
        inputParameters: {},
        metadata: metadata(at, now),
        ...more,
      };
      madeAt.set(entry, lane.clock);
      out.push(entry);
      return entry;
    };
    const run = (
      entry: any,
      at: Around,
      status: TaskStatus,
      time: number,
      more: any = {},
    ) => {
      const task = {
        referenceTaskName: entry.taskReferenceName,
        taskDefName: entry.name,
        taskType: entry.type,
        workflowTask: entry,
        status,
        iteration: 0,
        inputData: {},
        outputData: {},
        ...more,
      };
      madeAt.set(task, lane.clock);
      lane.clock += time;
      endOf.set(task, lane.clock);
      all.push(task);
      at.forEach((a) => a.run.members.push({ task, pass: a.pass }));
      ranIn.set(task, at);
      return task;
    };
    /** The code waits for the task: the SDK marks it as where the lane goes on from. */
    const waitFor = (task: any) => {
      task.waited = true;
      lane.last = task;
    };
    const hand = (failure: StepFailure) => {
      lane.handed = failure;
      lane.stepsWhenHanded = lane.steps;
      return failure;
    };
    /** The JOIN of these lanes: failed when a lane it waited for ended on a failure. */
    const joinTask = (entry: any, open: Lane[], at: Around, time: number) => {
      const failed = open
        .map((l) => l.last)
        .filter((t) => t?.status === COMPLETED_WITH_ERRORS);
      const task = run(
        entry,
        at,
        failed.length > 0 ? COMPLETED_WITH_ERRORS : COMPLETED,
        time,
      );
      task.waitedFor = failed;
      return task;
    };
    /** Forks the pending branches, tagged with the pass that started the first of them. */
    const fork = (now: Around, detached: boolean) => {
      if (pending.length === 0) return;
      const branches = pending;
      pending = [];
      const { at } = branches[0];
      const forkTasks: any[][] = branches.map(() => []);
      const more = { forkTasks };
      run(enter("fork", TaskType.FORK_JOIN, at, more, now), at, COMPLETED, 0);
      const n = ++forks;
      const runsBefore = runs.length;
      branches.forEach((b, i) => {
        b.lane = runLane(
          `fork_${n}.${i}`,
          b.steps,
          b.at,
          lane.clock,
          forkTasks[i],
        );
      });
      const passesOf = (b: Branch) =>
        b.at.map((a) => `${runs.indexOf(a.run)}:${a.pass}`).join();
      if (new Set(branches.map(passesOf)).size > 1) {
        [
          ...branches.flatMap((b) => b.at.map((a) => a.run)),
          ...runs.slice(runsBefore),
        ].forEach((loop) => (loop.inMixedFork = true));
      }
      branches
        .flatMap((b) => b.at.map((a) => a.run))
        .filter((loop) => !now.some((a) => a.run === loop))
        .forEach((loop) => (loop.inLateFork = true));
      if (!detached) return;
      // the server needs a JOIN after a fork; it completes at once when no code waits for it
      const entry = enter("fork_join", TaskType.JOIN, at, {}, now);
      entry.metadata.detached = true;
      run(entry, at, COMPLETED, 0);
    };
    const join = (branches: Branch[], at: Around) => {
      lane.steps++;
      fork(at, !branches.some((b) => pending.includes(b)));
      const joined = branches.map((b) => b.lane!);
      // a lane that ended already gets no JOIN
      const open = joined.filter((l) => l.end > lane.clock);
      if (open.length > 0) {
        const time = Math.max(...open.map((l) => l.end)) - lane.clock;
        waitFor(joinTask(enter("join", TaskType.JOIN, at), open, at, time));
      }
      const error = joined.find((l) => l.error)?.error;
      if (error) throw error instanceof StepFailure ? hand(error) : error;
    };

    const walk = (list: Step[], at: Around) => {
      for (const s of list) {
        if (all.length > MOST_TASKS) return;
        if (s.kind === "call") {
          if (at.length > 0 && r() < s.skipped) continue;
          lane.steps++;
          fork(at, true);
          const failed = r() < 0.7;
          const human = s.outcome === "unanswered";
          const entry = enter(
            s.name,
            human ? TaskType.HUMAN : TaskType.SIMPLE,
            at,
          );
          if (s.outcome === "retried") run(entry, at, FAILED, took());
          const caught = failed && (human || s.outcome === "fails");
          lane.last = run(
            entry,
            at,
            caught ? COMPLETED_WITH_ERRORS : COMPLETED,
            took(),
            {
              ...(caught && {
                outputData: {
                  "conductor.failedStatus": human ? "TIMED_OUT" : "FAILED",
                },
              }),
            },
          );
          waitFor(lane.last);
          if (caught && !human)
            throw hand(new StepFailure(entry.taskReferenceName));
        } else if (s.kind === "loop") {
          const loop: LoopRun = {
            name: s.name,
            items: s.forEach ? s.passes : undefined,
            lane: id,
            members: [],
            endedAt: 0,
            stepsAtEnd: 0,
          };
          runs.push(loop);
          try {
            for (let pass = 1; pass <= s.passes; pass++) {
              if (r() >= s.silent) walk(s.body, [...at, { run: loop, pass }]);
              // the SDK records the condition of a doWhile on the task its lane waited for last
              if (!s.forEach && lane.last) {
                (ranIn.get(lane.last) ?? [])
                  .filter((a) => a.run !== loop && a.run.name === loop.name)
                  .forEach((a) => (a.run.endOfSilentRun = true));
                (lane.last.recorded ??= {})[refOf(`${s.name}_again`)] = {
                  value: pass < s.passes,
                };
              }
            }
          } catch (e) {
            loop.thrown = e as StepFailure | OwnException;
            throw e;
          } finally {
            loop.endedAt = lane.clock;
            loop.stepsAtEnd = lane.steps;
          }
        } else if (s.kind === "plainFor") {
          for (let i = 0; i < s.times; i++) walk(s.body, at);
        } else if (s.kind === "serverLoop") {
          lane.steps++;
          fork(at, true);
          const ref = refOf(s.name);
          const body = {
            name: "step",
            taskReferenceName: `${ref}_${s.forEach ? "task" : "check"}`,
            type: TaskType.SIMPLE,
            inputParameters: {},
            metadata: { lane: id },
          };
          // a repeatUntil stops at the first check that passed; a forEach runs every item
          const passed = s.fails.indexOf(false);
          const made =
            s.forEach || passed < 0 ? s.fails : s.fails.slice(0, passed + 1);
          used.delete(ref);
          const entry = enter(s.name, TaskType.DO_WHILE, at, {
            loopOver: [body],
            inputParameters: s.forEach ? { _items: made.map((_, i) => i) } : {},
          });
          lane.last = run(entry, at, COMPLETED, 0, { iteration: made.length });
          const started = lane.last;
          waitFor(started);
          made.forEach((fails, i) =>
            run(body, at, fails ? COMPLETED_WITH_ERRORS : COMPLETED, took(), {
              referenceTaskName: `${body.taskReferenceName}__${i + 1}`,
              iteration: i + 1,
              loopOverTask: true,
              ...(fails && {
                outputData: { "conductor.failedStatus": "FAILED" },
              }),
            }),
          );
          endOf.set(started, lane.clock);
          if (s.forEach ? made.includes(true) : made.at(-1)) {
            throw hand(new StepFailure(body.taskReferenceName));
          }
        } else if (s.kind === "try") {
          try {
            walk(s.body, at);
          } catch (e) {
            if (!(e instanceof StepFailure)) throw e;
            walk(s.handler, at);
            if (s.then === "rethrow") throw e;
            if (s.then === "wrap")
              throw new OwnException(id === "main" ? at : undefined);
            if (s.then === "save") saved ??= e;
          }
        } else if (s.kind === "async") {
          lane.steps++;
          const branches = s.lanes.map((steps): Branch => ({ steps, at }));
          pending.push(...branches);
          if (s.join === "now") join(branches, at);
          else
            notJoined.push(...branches.map((branch) => ({ branch, by: id })));
        } else if (s.kind === "joinNext") {
          const next = notJoined.findIndex(({ by }) => by === "main");
          if (id === "main" && next >= 0) {
            join([notJoined.splice(next, 1)[0].branch], at);
          }
        } else if (s.kind === "throwSaved") {
          if (saved && id === "main") throw saved;
        } else {
          throw new OwnException(s.tagged && id === "main" ? at : undefined);
        }
      }
    };
    try {
      walk(steps, around);
    } catch (e) {
      lane.error = e as StepFailure | OwnException;
    }
    fork([], true); // the branches it did not join still run
    lane.end = lane.clock;
    lanes.push(lane);
    return lane;
  };

  const entries: any[] = [];
  const main = runLane("main", program, [], 0, entries);

  return { entries, main, all, lanes, runs, refOf, madeAt, endOf, ranIn };
};

export type Ran = ReturnType<typeof runProgram>;
