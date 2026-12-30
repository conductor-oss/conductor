import { TaskStatus, TaskType } from "types";

/**
 * Random programs whose steps fail, run by a small model of the SDK and the server. The model
 * knows how each loop of the code ended; the execution it returns holds only what the server
 * records. Used by nativeGraph.failures.test.ts.
 */

const { COMPLETED, COMPLETED_WITH_ERRORS, FAILED, IN_PROGRESS, CANCELED } =
  TaskStatus;

type Step =
  | { kind: "call"; name: string; outcome: Outcome; skipped: number }
  | {
      kind: "loop";
      name: string;
      passes: number;
      forEach: boolean;
      silent: number;
      body: Step[];
    }
  | { kind: "serverLoop"; name: string; forEach: boolean; fails: boolean[] }
  | {
      kind: "try";
      body: Step[];
      handler: Step[];
      then: "goOn" | "rethrow" | "wrap" | "save";
    }
  | { kind: "async"; name: string; lanes: Step[][]; join: "now" | "later" }
  | { kind: "joinNext" }
  | { kind: "throwSaved" }
  | { kind: "throwOwn"; tagged: boolean };
type Outcome = "completes" | "fails" | "unanswered" | "retried";

/** A task's failure, as the SDK throws it to the code. */
class StepFailure {
  constructor(readonly ref: string) {}
}
/** Any other exception. `at` is where it was thrown, when its stack shows the loops. */
class OwnException {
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
type Around = { run: LoopRun; pass: number }[];
type Lane = {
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

const random = (seed: number) => () => {
  seed = (seed + 0x6d2b79f5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};

const generate = (r: () => number): Step[] => {
  const int = (n: number) => Math.floor(r() * n);
  let names = 0;
  const steps = (depth: number, min = 1): Step[] =>
    Array.from({ length: min + int(2) }, () => step(depth));
  const step = (depth: number): Step => {
    const name = `n${++names}`;
    const k = r();
    if (depth >= 4 || k < 0.36) {
      const o = r();
      const outcome =
        o < 0.55
          ? "completes"
          : o < 0.85
            ? "fails"
            : o < 0.93
              ? "unanswered"
              : "retried";
      return { kind: "call", name, outcome, skipped: r() < 0.5 ? 0 : 0.5 };
    }
    if (k < 0.6) {
      return {
        kind: "loop",
        name,
        passes: 1 + int(4),
        forEach: r() < 0.7,
        silent: r() < 0.5 ? 0 : 0.4,
        body: steps(depth + 1),
      };
    }
    if (k < 0.78) {
      const t = r();
      return {
        kind: "try",
        body: steps(depth + 1),
        handler: r() < 0.7 ? steps(depth + 1) : [],
        then:
          t < 0.45 ? "goOn" : t < 0.8 ? "rethrow" : t < 0.9 ? "wrap" : "save",
      };
    }
    if (k < 0.85) {
      return {
        kind: "serverLoop",
        name,
        forEach: r() < 0.5,
        fails: Array.from({ length: 1 + int(3) }, () => r() < 0.4),
      };
    }
    if (k < 0.93) {
      return {
        kind: "async",
        name,
        lanes: Array.from({ length: 1 + int(2) }, () => steps(depth + 1)),
        join: r() < 0.5 ? "now" : "later",
      };
    }
    if (k < 0.96) return { kind: "joinNext" };
    if (k < 0.98) return { kind: "throwSaved" };
    return { kind: "throwOwn", tagged: r() < 0.7 };
  };
  return [
    ...steps(0, 2),
    ...(r() < 0.3 ? [{ kind: "throwSaved" } as Step] : []),
  ];
};

const MOST_TASKS = 80;

export const failingProgram = (seed: number) => {
  const r = random(seed);
  const program = generate(r);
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

  let status = main.error ? "FAILED" : "COMPLETED";
  let end = main.error ? main.end : Math.max(...lanes.map((l) => l.end));
  if (r() < 0.4) {
    status = r() < 0.6 ? "RUNNING" : "TERMINATED";
    end *= r();
  }
  let terminate: any;
  if (status === "FAILED") {
    const { error } = main;
    if (
      error instanceof StepFailure &&
      error === main.handed &&
      main.steps === main.stepsWhenHanded
    ) {
      // let go as it was handed: the task gets back the status it failed with
      const failed = all.filter(
        (t) =>
          t.workflowTask.taskReferenceName === error.ref &&
          t.status === COMPLETED_WITH_ERRORS,
      );
      failed.at(-1).status = FAILED;
    } else {
      const at = error instanceof OwnException ? (error.at ?? []) : [];
      const entry = {
        name:
          error instanceof StepFailure
            ? "TaskFailure"
            : "IllegalStateException",
        taskReferenceName: refOf("throw"),
        type: TaskType.TERMINATE,
        inputParameters: {
          terminationReason:
            error instanceof StepFailure
              ? `task ${error.ref} FAILED: failed`
              : "IllegalStateException: failed",
        },
        metadata: {
          lane: "main",
          ...(at.length > 0 && {
            loops: at.map((a) => a.run.name),
            passes: at.map((a) => a.pass),
          }),
        },
      };
      madeAt.set(entry, end);
      entries.push(entry);
      terminate = {
        referenceTaskName: "throw",
        taskDefName: entry.name,
        taskType: entry.type,
        workflowTask: entry,
        status: FAILED,
        iteration: 0,
        inputData: {},
        outputData: {},
      };
      terminate.referenceTaskName = entry.taskReferenceName;
      madeAt.set(terminate, end);
      endOf.set(terminate, end);
      at.forEach((a) => a.run.members.push({ task: terminate, pass: a.pass }));
    }
  }

  // what the server had recorded when the execution stopped
  const until = (list: any[]): any[] =>
    list
      .filter((e) => madeAt.get(e)! <= end)
      .map((e) => {
        if (e.forkTasks) e.forkTasks = e.forkTasks.map(until);
        return e;
      });
  // the steps that failed and whose failure the code got: what the drawing has to find
  const failures = new Set(
    all.filter(
      (t) =>
        t.status === COMPLETED_WITH_ERRORS &&
        t.taskType !== TaskType.HUMAN &&
        (t.taskType !== TaskType.JOIN ||
          t.waitedFor.some((f: any) => f.taskType !== TaskType.HUMAN)),
    ),
  );
  /** Whether what ended the loop failed the workflow, with no step made in between. */
  const isThrownOut = (run: LoopRun) =>
    status === "FAILED" &&
    run.lane === "main" &&
    main.error === run.thrown &&
    main.steps === run.stepsAtEnd;
  const definition = until(entries);
  const tasks = all
    .filter(
      (t) =>
        madeAt.get(t)! < end || (madeAt.get(t) === end && endOf.get(t) === end),
    )
    .sort((a, b) => madeAt.get(a)! - madeAt.get(b)!);
  if (terminate) tasks.push(terminate);
  tasks.forEach((t, i) => {
    t.taskId = `t-${i + 1}`;
    t.seq = i + 1;
    t.startTime = i + 1;
    t.endTime = i + 1;
    if (endOf.get(t)! > end) {
      t.status = status === "RUNNING" ? IN_PROGRESS : CANCELED;
      t.outputData = {};
    }
  });
  tasks.forEach((t) => {
    if (t.waitedFor?.length > 0 && t.status === COMPLETED_WITH_ERRORS) {
      t.reasonForIncompletion = `${t.waitedFor.map((f: any) => `${f.taskDefName}/${f.taskId} `).join("")}completed with errors`;
    }
    delete t.waitedFor;
  });
  lanes.forEach((l) => {
    if (l.end <= end && tasks.includes(l.last))
      l.last.continuation = { done: true };
  });

  return {
    execution: {
      status,
      workflowDefinition: { metadata: { native: {} }, tasks: definition },
      tasks,
    },
    runs: runs.filter((run) => run.members.some((m) => tasks.includes(m.task))),
    /** What the loop did, as the spec says to draw it. */
    truthOf: (run: LoopRun) => {
      const members = run.members.filter((m) => tasks.includes(m.task));
      const reached = Math.max(...members.map((m) => m.pass));
      const latest = [
        ...new Map(
          members.map((m) => [m.task.referenceTaskName, m.task.status]),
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
        status: isThrownOut(run) ? FAILED : COMPLETED_WITH_ERRORS,
        iteration: reached,
      };
    },
    /** What the limits in the spec depend on. */
    factsOf: (run: LoopRun) => {
      const members = run.members.filter((m) => tasks.includes(m.task));
      const reached = Math.max(...members.map((m) => m.pass));
      const lane = (task: any) => task.workflowTask.metadata.lane;
      const lastPass = members
        .filter((m) => m.pass === reached)
        .map((m) => m.task);
      const failed = lastPass.filter((t) => failures.has(t));
      const { thrown } = run;
      const thrownBy = lastPass.filter(
        (t) =>
          thrown instanceof StepFailure &&
          t.workflowTask.taskReferenceName === thrown.ref,
      );
      const innerLoops = (task: any) => {
        const at = ranIn.get(task)!;
        return at.slice(at.findIndex((a) => a.run === run) + 1);
      };
      // the tasks its lane made, in order: whether one after the loop is not of the loop
      const ofLane = all.filter(
        (t) => tasks.includes(t) && lane(t) === run.lane,
      );
      const inRun = (t: any) => ranIn.get(t)!.some((a) => a.run === run);
      const wentOn = ofLane.slice(ofLane.findLastIndex(inRun) + 1).length > 0;
      return {
        handled: !thrown,
        ownException: thrown instanceof OwnException,
        thrownOut: isThrownOut(run),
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
            a.run.members.some(
              (m) => tasks.includes(m.task) && m.pass > a.pass,
            ),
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
    },
  };
};
