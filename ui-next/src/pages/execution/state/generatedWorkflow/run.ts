import { TaskStatus, TaskType } from "types";
import type { Statement } from "./program";

/**
 * Stage 2: run the code, and make the entries and the tasks that the SDK and the server would.
 *
 * A failure is a real exception here: it goes up through the loops and the `try` statements as it
 * does in Java. So each loop knows what ended it, and `LoopRun` has it for stage 4.
 */

const { COMPLETED, COMPLETED_WITH_ERRORS, FAILED } = TaskStatus;

/** What the SDK throws to the code when a task fails. */
export class TaskFailure {
  constructor(
    readonly ref: string,
    readonly status: TaskStatus,
  ) {}
}
/** Any other exception. `at` is where it was thrown, when its stack shows the loops. */
export class OwnException {
  constructor(readonly at?: Around) {}
}
type Thrown = TaskFailure | OwnException;

/** One run of a loop, and how it really ended. */
export type LoopRun = {
  name: string;
  /** How many items a `forEach` has. */
  items?: number;
  /** The lane that ran it. */
  lane: string;
  members: { task: any; pass: number }[];
  endedAt: number;
  /** What stopped it, and in which pass, if it did not end by itself. */
  thrown?: Thrown;
  thrownInPass?: number;
  /** How many calls its lane had made when it ended: more later means that the code went on. */
  callsAtEnd: number;

  // what is recorded of it in a way that hides how it ended; see KNOWN_WRONG_DRAWINGS
  /** A later run of this `doWhile` called nothing, and recorded its end on this run's last task. */
  hasEndOfLaterRun?: boolean;
  /** One fork has branches of several passes, and has the number of the first pass only. */
  inMixedFork?: boolean;
  /** Entries of it come after an entry that is not of it. */
  isSplit?: boolean;
};

/** The loops around a statement, outermost first, and the pass each one is in. */
export type Around = { run: LoopRun; pass: number }[];

/** The main code, or an `async` branch: code that runs on its own. */
export type Lane = {
  id: string;
  entries: any[];
  /** The tasks that it and the branches it started made. */
  tasks: any[];
  /** The loops that it and the branches it started ran. */
  runs: LoopRun[];
  branches: Lane[];
  start: number;
  clock: number;
  end: number;
  error?: Thrown;
  /** The last task it waited for, and how many tasks there were when that one ended. */
  last?: any;
  tasksAtLast: number;
  callsMade: number;
  /** The last failure it got, and how many calls it had made then. */
  handed?: { failure: TaskFailure; callsMade: number };
};

/** Branches started with no call in between: the SDK puts them in one fork. */
type Group = { id: number; at: Around; members: { lane: Lane; at: Around }[] };

/** The code never gets the failure of these: it does not wait, or gets an empty answer. */
export const NEVER_THROWN = [
  TaskType.HUMAN,
  TaskType.EVENT,
  TaskType.START_WORKFLOW,
];

const MOST_TASKS = 80;
const CASE = "a";

export const runProgram = (program: Statement[], r: () => number) => {
  const pick = <T>(...values: T[]) => values[Math.floor(r() * values.length)];
  const someTime = () => 0.1 + r();

  const used = new Set<string>();
  const refOf = (name: string) => {
    let ref = name;
    for (let n = 2; used.has(ref); n++) ref = `${name}_${n}`;
    used.add(ref);
    return ref;
  };
  // when each entry and task was made, and ended: the recording can stop at any time
  const madeAt = new Map<any, number>();
  const endOf = new Map<any, number>();
  const loopsAround = new Map<any, Around>();
  const taskOf = new Map<any, any>();
  const lanes: Lane[] = [];
  let tasksMade = 0;
  let groups = 0;
  let saved: TaskFailure | undefined;
  const notJoined: { branch: Lane; by: string }[] = [];

  /** The tasks that a JOIN of a branch looks at: the last one of it, and of each fork in it. */
  const lastTasks = (entries: any[]): any[] => {
    const caseOf = (entry: any): any[] => entry.decisionCases?.[CASE] ?? [];
    const inForks = (entry: any): any[] => [
      ...(entry.forkTasks ?? []).flatMap(lastTasks),
      ...caseOf(entry).flatMap(inForks),
    ];
    const last = (list: any[]): any => {
      const entry = list.at(-1);
      return caseOf(entry).length > 0 ? last(caseOf(entry)) : taskOf.get(entry);
    };
    return [...entries.flatMap(inForks), last(entries)];
  };

  const runLane = (
    id: string,
    program: Statement[],
    around: Around,
    start: number,
    /** The task whose end started this code: values that the code records go on it. */
    startedBy?: any,
  ): Lane => {
    const lane: Lane = {
      id,
      entries: [],
      tasks: [],
      runs: [],
      branches: [],
      start,
      clock: start,
      end: start,
      tasksAtLast: 0,
      callsMade: 0,
    };
    /** The list that the next entry goes in: the lane's, or that of a `switchOn` case. */
    let list = lane.entries;
    let group: Group | undefined;

    // --- entries and tasks

    const makeEntry = (
      name: string,
      type: string,
      at: Around,
      more: any = {},
      /** The loops around the code. A fork is made after its branches start, so it can differ from `at`. */
      codeAt = at,
    ) => {
      // only the lane that runs a forEach knows how many items it has, until it ends by itself; a
      // fork made in the next run of the loop has the number of that run
      const loopItems = Object.fromEntries(
        at
          .filter(({ run }) => run.lane === id)
          .map(({ run }) => {
            const running = codeAt.find((a) => a.run.name === run.name)?.run;
            return [run.name, (running ?? (run.thrown && run))?.items];
          })
          .filter(([, items]) => items),
      );
      const entry = {
        name,
        taskReferenceName: refOf(name),
        type,
        inputParameters: {},
        metadata: {
          lane: id,
          ...(at.length > 0 && {
            loops: at.map((a) => a.run.name),
            passes: at.map((a) => a.pass),
          }),
          ...(Object.keys(loopItems).length > 0 && { loopItems }),
        },
        ...more,
      };
      madeAt.set(entry, lane.clock);
      list.push(entry);
      return entry;
    };
    const makeTask = (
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
        outputData: {},
        ...more,
      };
      tasksMade++;
      madeAt.set(task, lane.clock);
      lane.clock += time;
      endOf.set(task, lane.clock);
      taskOf.set(entry, task);
      loopsAround.set(task, at);
      lane.tasks.push(task);
      at.forEach(({ run, pass }) => run.members.push({ task, pass }));
      return task;
    };
    /** The code waited for this task: the SDK continues the lane from it. */
    const waitedFor = (task: any) => {
      task.waited = true;
      lane.last = task;
      lane.tasksAtLast = lane.tasks.length;
    };
    const failWith = (failure: TaskFailure) => {
      lane.handed = { failure, callsMade: lane.callsMade };
      return failure;
    };

    // --- async branches

    const endedAtOnce = (branch: Lane) => branch.last === undefined;

    /** Puts the branches started since the last call in a fork, with no wait for them. */
    const fork = (codeAt: Around, { detached } = { detached: true }) => {
      if (!group) return;
      const { at, members } = group;
      group = undefined;
      // a branch that ended at once is not in the fork: its entries go in this lane's list
      for (const { lane: branch } of members.filter((m) =>
        endedAtOnce(m.lane),
      )) {
        list.push(...branch.entries);
        lane.tasks.push(...branch.tasks);
      }
      const forked = members.filter((m) => !endedAtOnce(m.lane));
      if (forked.length === 0) return;
      const forkTasks = forked.map((m) => m.lane.entries);
      const entry = makeEntry(
        "fork",
        TaskType.FORK_JOIN,
        at,
        { forkTasks },
        codeAt,
      );
      makeTask(entry, at, COMPLETED, 0);
      lane.tasks.push(...forked.flatMap((m) => m.lane.tasks));

      const samePasses = (a: Around, b: Around) =>
        a.length === b.length &&
        a.every((x, i) => x.run === b[i].run && x.pass === b[i].pass);
      if (members.some((m) => !samePasses(m.at, at))) {
        members
          .flatMap((m) => [...m.at.map((a) => a.run), ...m.lane.runs])
          .forEach((run) => (run.inMixedFork = true));
      }
      if (detached) {
        // the server needs a JOIN after a fork: this one completes at once
        const join = makeEntry("fork_join", TaskType.JOIN, at, {}, codeAt);
        makeTask(join, at, COMPLETED, 0);
      }
    };

    const startBranch = (branch: Statement[], at: Around): Lane => {
      group ??= { id: ++groups, at, members: [] };
      const started = runLane(
        `fork_${group.id}.${group.members.length}`,
        branch,
        at,
        lane.clock,
        lane.last ?? startedBy,
      );
      group.members.push({ lane: started, at });
      lane.branches.push(started);
      lane.runs.push(...started.runs);
      return started;
    };

    /** What still runs of a branch: itself, or the branches it started and did not join. */
    const unfinished = (branch: Lane): Lane[] =>
      branch.end > lane.clock ? [branch] : branch.branches.flatMap(unfinished);

    const join = (branches: Lane[], at: Around) => {
      lane.callsMade++;
      if (group?.members.every((m) => endedAtOnce(m.lane))) fork(at);
      const running = [...new Set(branches.flatMap(unfinished))];
      if (running.length > 0) {
        const isNew = group?.members.some((m) => running.includes(m.lane));
        fork(at, { detached: !isNew });
        const looksAt = running.flatMap((branch) => lastTasks(branch.entries));
        const failed = looksAt.filter(
          (task) => task.status === COMPLETED_WITH_ERRORS,
        );
        const end = Math.max(
          ...running.map((branch) => branch.end),
          ...looksAt.map((task) => endOf.get(task)!),
        );
        const task = makeTask(
          makeEntry("join", TaskType.JOIN, at),
          at,
          failed.length > 0 ? COMPLETED_WITH_ERRORS : COMPLETED,
          end - lane.clock,
          { failed },
        );
        waitedFor(task);
      }
      const error = branches.find((branch) => branch.error)?.error;
      if (error) throw error instanceof TaskFailure ? failWith(error) : error;
    };

    // --- what each statement does

    const call = (s: Statement & { kind: "call" }, at: Around) => {
      if (at.length > 0 && r() < s.chanceToSkip) return;
      lane.callsMade++;
      fork(at);
      const fails = r() < 0.7;
      if (s.outcome === "not waited for") {
        const type = pick(TaskType.EVENT, TaskType.START_WORKFLOW);
        const status = fails ? COMPLETED_WITH_ERRORS : COMPLETED;
        makeTask(makeEntry(s.name, type, at), at, status, 0);
        return;
      }
      const isHuman = s.outcome === "a human task that may time out";
      const type = isHuman ? TaskType.HUMAN : TaskType.SIMPLE;
      const entry = makeEntry(s.name, type, at);
      if (s.outcome === "fails once, and is retried") {
        makeTask(entry, at, FAILED, someTime());
      }
      if (!fails || !(isHuman || s.outcome === "may fail")) {
        waitedFor(makeTask(entry, at, COMPLETED, someTime()));
        return;
      }
      const failedStatus = isHuman
        ? TaskStatus.TIMED_OUT
        : pick(
            FAILED,
            TaskStatus.FAILED_WITH_TERMINAL_ERROR,
            TaskStatus.TIMED_OUT,
          );
      waitedFor(
        makeTask(entry, at, COMPLETED_WITH_ERRORS, someTime(), {
          outputData: { "conductor.failedStatus": failedStatus },
        }),
      );
      if (!isHuman) {
        throw failWith(new TaskFailure(entry.taskReferenceName, failedStatus));
      }
    };

    const loop = (s: Statement & { kind: "loop" }, at: Around) => {
      const passes = 1 + Math.floor(r() * s.passes);
      const run: LoopRun = {
        name: s.name,
        items: s.forEach ? passes : undefined,
        lane: id,
        members: [],
        endedAt: 0,
        callsAtEnd: 0,
      };
      lane.runs.push(run);
      let pass = 1;
      try {
        for (; pass <= passes; pass++) {
          if (r() >= s.chanceOfEmptyPass)
            execute(s.body, [...at, { run, pass }]);
          if (!s.forEach) recordCondition(run, pass < passes);
        }
      } catch (e) {
        run.thrown = e as Thrown;
        run.thrownInPass = pass;
        throw e;
      } finally {
        run.endedAt = lane.clock;
        run.callsAtEnd = lane.callsMade;
      }
    };
    /** The SDK records the condition of a doWhile on the task that the code continued from. */
    const recordCondition = (run: LoopRun, goesOn: boolean) => {
      const on = lane.last ?? startedBy;
      const ref = refOf(`${run.name}_again`);
      if (!on) return;
      on.recorded = { ...on.recorded, [ref]: { value: goesOn } };
      loopsAround
        .get(on)!
        .filter((a) => a.run !== run && a.run.name === run.name)
        .forEach((a) => (a.run.hasEndOfLaterRun = true));
    };

    const serverLoop = (s: Statement & { kind: "serverLoop" }, at: Around) => {
      lane.callsMade++;
      fork(at);
      // a forEach runs every item; a repeatUntil stops at the first check that passes
      const firstSuccess = s.fails.indexOf(false);
      const fails =
        s.forEach || firstSuccess < 0
          ? s.fails
          : s.fails.slice(0, firstSuccess + 1);
      const entry = makeEntry(s.name, TaskType.DO_WHILE, at, {
        inputParameters: s.forEach ? { _items: fails.map((_, i) => i) } : {},
      });
      const body = {
        name: "task",
        taskReferenceName: `${entry.taskReferenceName}_${s.forEach ? "task" : "check"}`,
        type: TaskType.SIMPLE,
        inputParameters: {},
        metadata: { lane: id },
      };
      entry.loopOver = [body];
      const task = makeTask(entry, at, COMPLETED, 0, {
        iteration: fails.length,
      });
      fails.forEach((failed, i) =>
        makeTask(
          body,
          at,
          failed ? COMPLETED_WITH_ERRORS : COMPLETED,
          someTime(),
          {
            referenceTaskName: `${body.taskReferenceName}__${i + 1}`,
            iteration: i + 1,
            loopOverTask: true,
            outputData: failed ? { "conductor.failedStatus": FAILED } : {},
          },
        ),
      );
      endOf.set(task, lane.clock);
      waitedFor(task);
      if (s.forEach ? fails.includes(true) : fails.at(-1)) {
        throw failWith(new TaskFailure(body.taskReferenceName, FAILED));
      }
    };

    const switchOn = (s: Statement & { kind: "switch" }, at: Around) => {
      lane.callsMade++;
      fork(at);
      const entry = makeEntry(s.name, TaskType.SWITCH, at, {
        decisionCases: { [CASE]: [] },
      });
      // a case that is not taken has a preview of its calls
      const preview = {
        name: "other",
        taskReferenceName: refOf("other_if_default"),
        type: TaskType.SIMPLE,
        metadata: { lane: id, preview: true },
      };
      entry.defaultCase = [preview];
      madeAt.set(preview, lane.clock);
      makeTask(entry, at, COMPLETED, 0);
      const outer = list;
      list = entry.decisionCases[CASE];
      try {
        execute(s.body, at);
        fork(at);
      } catch (e) {
        // the fork and the TERMINATE that come next go after the switch: a loop in it is in two parts
        [
          ...(group?.members.flatMap((m) => m.at) ?? []),
          ...((e instanceof OwnException && e.at) || []),
        ]
          .filter(({ run }) => !at.some((a) => a.run === run))
          .forEach(({ run }) => (run.isSplit = true));
        throw e;
      } finally {
        list = outer;
      }
    };

    const tryCatch = (s: Statement & { kind: "try" }, at: Around) => {
      try {
        execute(s.body, at);
      } catch (e) {
        if (!(e instanceof TaskFailure || s.catches === "Exception")) throw e;
        execute(s.handler, at);
        if (s.then === "rethrow") throw e;
        if (s.then === "wrap") throw ownException(at);
        if (s.then === "save") saved ??= e as TaskFailure;
      }
    };
    /** The loops around a `throw` in an `async` branch are not known. */
    const ownException = (at: Around) =>
      new OwnException(id === "main" ? at : undefined);

    const execute = (statements: Statement[], at: Around) => {
      for (const s of statements) {
        if (tasksMade > MOST_TASKS) return;
        switch (s.kind) {
          case "call":
            call(s, at);
            break;
          case "loop":
            loop(s, at);
            break;
          case "plainFor":
            for (let i = 0; i < s.times; i++) execute(s.body, at);
            break;
          case "serverLoop":
            serverLoop(s, at);
            break;
          case "switch":
            switchOn(s, at);
            break;
          case "try":
            tryCatch(s, at);
            break;
          case "async": {
            lane.callsMade++;
            const branches = s.branches.map((branch) =>
              startBranch(branch, at),
            );
            if (s.join === "now") join(branches, at);
            else
              notJoined.push(...branches.map((branch) => ({ branch, by: id })));
            break;
          }
          case "joinNext": {
            const next = notJoined.findIndex(({ by }) => by === "main");
            if (id === "main" && next >= 0) {
              join([notJoined.splice(next, 1)[0].branch], at);
            }
            break;
          }
          case "throwSaved":
            if (saved && id === "main") throw saved;
            break;
          case "throwOwn":
            throw s.inOverloadedMethod ? new OwnException() : ownException(at);
        }
      }
    };

    try {
      execute(program, around);
    } catch (e) {
      lane.error = e as Thrown;
    }
    fork([]); // the branches it did not join still run
    lane.end = lane.clock;
    lanes.push(lane);
    return lane;
  };

  const main = runLane("main", program, [], 0);
  return { main, lanes, refOf, madeAt, endOf, loopsAround };
};

export type Ran = ReturnType<typeof runProgram>;
