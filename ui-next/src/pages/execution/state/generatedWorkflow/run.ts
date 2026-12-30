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
};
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
  const notJoined: Lane[] = [];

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

    const metadata = (at: Around) => {
      // the items are known to the lane that runs the loop only
      const own = at.filter((a) => a.run.items && a.run.lane === id);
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
    const enter = (name: string, type: string, at: Around, more: any = {}) => {
      const entry = {
        name,
        taskReferenceName: refOf(name),
        type,
        inputParameters: {},
        metadata: metadata(at),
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
    const hand = (failure: StepFailure) => {
      lane.handed = failure;
      lane.stepsWhenHanded = lane.steps;
      return failure;
    };
    const join = (joined: Lane[], at: Around) => {
      lane.steps++;
      // a lane that ended already gets no JOIN
      const open = joined.filter((l) => l.end > lane.clock);
      if (open.length > 0) {
        const failed = open
          .map((l) => l.last)
          .filter((t) => t?.status === COMPLETED_WITH_ERRORS);
        const task = run(
          enter("join", TaskType.JOIN, at),
          at,
          failed.length > 0 ? COMPLETED_WITH_ERRORS : COMPLETED,
          Math.max(...open.map((l) => l.end)) - lane.clock,
        );
        task.waitedFor = failed;
        lane.last = task;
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
            }
          } catch (e) {
            loop.thrown = e as StepFailure | OwnException;
            throw e;
          } finally {
            loop.endedAt = lane.clock;
            loop.stepsAtEnd = lane.steps;
          }
        } else if (s.kind === "serverLoop") {
          lane.steps++;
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
          const forkTasks: any[][] = s.lanes.map(() => []);
          run(
            enter(s.name, TaskType.FORK_JOIN, at, { forkTasks }),
            at,
            COMPLETED,
            0,
          );
          const id = ++forks;
          const started = s.lanes.map((l, i) =>
            runLane(`fork_${id}.${i}`, l, at, lane.clock, forkTasks[i]),
          );
          if (s.join === "now") join(started, at);
          else notJoined.push(...started);
        } else if (s.kind === "joinNext") {
          const next = notJoined.findIndex((l) => l !== lane);
          if (id === "main" && next >= 0) join(notJoined.splice(next, 1), at);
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
    lane.end = lane.clock;
    lanes.push(lane);
    return lane;
  };

  const entries: any[] = [];
  const main = runLane("main", program, [], 0, entries);

  return { entries, main, all, lanes, runs, refOf, madeAt, endOf, ranIn };
};

export type Ran = ReturnType<typeof runProgram>;
