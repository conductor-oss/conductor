import { TaskStatus, TaskType } from "types";

/**
 * A workflow generated from code (an SDK's native workflow) is drawn as what it ran: the
 * execution's own definition, the tasks in the order the code called them. Plain Java (an if, a
 * switch, a for loop) is code and has no task. A loop of the code (`doWhile`, or a `forEach` whose
 * body is code) has no task on the server either, so it is read here from the entries tagged with
 * it (`metadata.loops`, `metadata.passes`; 03-server-changes.md, UI):
 *
 * - a run of the loop is a stretch of entries tagged with it; a new run starts where the pass of a
 *   loop around it changes or its own pass goes back down, so a nested loop has one run per pass
 *   of the outer one. The first run is named after the loop, the next ones `name_2`, `name_3`, ...
 * - each run is a DO_WHILE entry holding the entries it made, and a DO_WHILE task whose
 *   iterations are its passes, and whose output for each pass names what ran in it; a nested
 *   run's task is a task of the outer run, named in the outer run's output for its outer pass.
 * - each task made in a run, and each entry nested in one (a fork's lane), gets the run as its
 *   `parentTaskReferenceName` and its pass as its `iteration`. A loop the server runs (a `forEach`
 *   of one task call, a `repeatUntil`) keeps its own `iteration`, which is how many it made.
 *
 * A run has ended when its own lane went on: an entry outside it follows in the lane's list, the
 * server marked the lane done, or the execution completed. Another lane going on says nothing, nor
 * does a fork's JOIN, which is there while the lanes still run.
 *
 * The diagram then draws, in the iteration selected, only the tasks that ran in it
 * (`executionMapper`, `drawnInParents`). This is done once, when the execution is fetched; from
 * then on the execution is drawn as any other is.
 */

const SHOWN = "nativeGraphShown";

const loopsOf = (entry: any): string[] =>
  Array.isArray(entry?.metadata?.loops) ? entry.metadata.loops : [];

const passAt = (entry: any, depth: number): number => {
  const pass = entry?.metadata?.passes?.[depth];
  return typeof pass === "number" ? pass : 1;
};

const bodyLists = (entry: any): any[][] => [
  ...Object.values(entry?.decisionCases ?? {}),
  entry?.defaultCase ?? [],
  entry?.loopOver ?? [],
];

/**
 * Whether the code never gets the failure of a task: it does not wait for an event or a workflow
 * it starts, and a human task nobody answered in time gives it an empty answer.
 */
const isNotThrown = (task: any) =>
  task.taskType === TaskType.EVENT ||
  task.taskType === TaskType.START_WORKFLOW ||
  (task.taskType === TaskType.HUMAN &&
    task.outputData?.["conductor.failedStatus"] === TaskStatus.TIMED_OUT);

/** A task's reference in the definition: a loop the server runs names those of its body `ref__1`, ... */
const definedRef = (task: any): string =>
  task.workflowTask?.taskReferenceName ?? task.referenceTaskName;

const MAIN = "main";

/** The lane of the code that made an entry. */
const laneOf = (entry: any): string => entry?.metadata?.lane ?? MAIN;

/**
 * The lane that a list of entries is of. A lane that ended at once has its entries in the list of
 * the lane that started it, whose number is lower: `main`, then `fork_1.0`, `fork_2.0`, ...
 */
const laneOfList = (list: any[]): string => {
  const numberOf = (lane: string) => Number(/^fork_(\d+)/.exec(lane)?.[1] ?? 0);
  return list
    .map(laneOf)
    .reduce((a, b) => (numberOf(b) < numberOf(a) ? b : a), laneOf(list[0]));
};

/**
 * Whether a doWhile made no other pass because its condition was false. The SDK records the
 * condition after each pass, on the last task of the pass: `<loop>_again`, `<loop>_again_2`, ...
 */
const endedByItself = (task: any, loop: string): boolean =>
  Object.entries<any>(task?.continuation?.recorded ?? {}).some(
    ([name, record]) =>
      record?.value === false && name.replace(/_\d+$/, "") === `${loop}_again`,
  );

/** One run of a loop of the code. */
type Run = {
  ref: string;
  loop: string;
  /** The run of the loop around it, and the pass of that run it is in. */
  outer?: Run;
  outerPass?: number;
  lastPass: number;
  /** The lane that runs the loop. */
  lane: string;
  /** Whether it started an async lane in a pass after `lastPass`. */
  wentOn?: boolean;
  /** Whether an entry outside it follows in its lane. */
  left?: boolean;
  /** Why that entry fails the workflow: `task <ref> <status>: ...` when it throws a task's failure. */
  threw?: string;
};

/** Where an entry ran: the runs around it, outermost first, and its pass of each. */
type Place = { run: Run; pass: number };

/**
 * The runs of the loops of the code, in the order they started, and each entry's place in them,
 * by reference name. An entry nested in another (the lanes of a fork) is in the runs of the one
 * around it, and in the runs of any loop of its own inside them.
 */
const readRuns = (tasks: any[]) => {
  const runs: Run[] = [];
  const placeOf = new Map<string, Place[]>();
  const named = new Map<string, number>();

  /**
   * Reads the list of a lane, and returns the runs in it that no later entry of the list is
   * outside of. Another lane that ended at once has its entries in the list too.
   */
  const scan = (list: any[], around: Place[], lane: string): Set<Run> => {
    const open: Run[] = [];
    const running = new Set<Run>();
    for (const entry of list ?? []) {
      const loops = loopsOf(entry);
      const places = [...around];
      // a fork can hold the lanes of several passes, and is in the first of them
      around.forEach(({ run }, depth) => {
        if (passAt(entry, depth) > run.lastPass) {
          run.wentOn = true;
        }
      });
      for (let depth = around.length; depth < loops.length; depth++) {
        const outer = places[depth - 1];
        const pass = passAt(entry, depth);
        let run = open[depth];
        if (
          !run ||
          run.loop !== loops[depth] ||
          run.outer !== outer?.run ||
          run.outerPass !== outer?.pass ||
          pass < run.lastPass
        ) {
          const n = (named.get(loops[depth]) ?? 0) + 1;
          named.set(loops[depth], n);
          run = {
            ref: n === 1 ? loops[depth] : `${loops[depth]}_${n}`,
            loop: loops[depth],
            outer: outer?.run,
            outerPass: outer?.pass,
            lastPass: pass,
            lane,
          };
          runs.push(run);
          open[depth] = run;
        }
        if (pass > run.lastPass) run.wentOn = false;
        run.lastPass = pass;
        places.push({ run, pass });
      }
      // a run ends where an entry outside it comes
      open.length = places.length;
      placeOf.set(entry.taskReferenceName, places);
      running.forEach((run) => {
        if (!places.some((p) => p.run === run)) {
          run.left = true;
          // any task can have an input of this name
          if (entry.type === TaskType.TERMINATE) {
            run.threw = entry.inputParameters?.terminationReason;
          }
          running.delete(run);
        }
      });
      places.slice(around.length).forEach((p) => running.add(p.run));
      // a fork's lanes go on by themselves; the entries of a switch are this lane's
      (entry.forkTasks ?? []).forEach((l: any[]) =>
        scan(l, places, laneOfList(l)),
      );
      bodyLists(entry).forEach((l) =>
        scan(l, places, lane).forEach((run) => running.add(run)),
      );
    }
    return running;
  };
  scan(tasks, [], laneOfList(tasks));
  return { runs, placeOf };
};

/** A run of a loop of the code as a definition's DO_WHILE: its body is every entry it made. */
const loopEntry = (run: Run, body: any[]) => ({
  name: run.loop,
  taskReferenceName: run.ref,
  type: TaskType.DO_WHILE,
  inputParameters: {},
  loopCondition: "",
  loopOver: body,
  metadata: { loop: run.loop },
});

const statusOf = (statuses: TaskStatus[]): TaskStatus => {
  if (
    statuses.some(
      (s) => s === TaskStatus.IN_PROGRESS || s === TaskStatus.SCHEDULED,
    )
  ) {
    return TaskStatus.IN_PROGRESS;
  }
  for (const failed of [
    TaskStatus.FAILED,
    TaskStatus.FAILED_WITH_TERMINAL_ERROR,
    TaskStatus.TIMED_OUT,
    TaskStatus.CANCELED,
  ]) {
    if (statuses.includes(failed)) return failed;
  }
  return TaskStatus.COMPLETED;
};

export const withNativeGraph = <
  E extends { tasks?: any[]; workflowDefinition?: any },
>(
  execution: E,
): E => {
  const definition = execution?.workflowDefinition;
  if (definition?.metadata?.native == null || (execution as any)[SHOWN]) {
    return execution;
  }
  const { runs, placeOf } = readRuns(definition.tasks ?? []);
  const places = (ref: string): Place[] => placeOf.get(ref) ?? [];

  /** The run list, each stretch of a run as that run's DO_WHILE. */
  const asRun = (list: any[], depth: number): any[] => {
    const out: any[] = [];
    let open: { run: Run; body: any[] } | undefined;
    for (const entry of list ?? []) {
      const run = places(entry.taskReferenceName)[depth]?.run;
      if (run) {
        if (open?.run !== run) {
          open = { run, body: [] };
          out.push(open);
        }
        open.body.push(entry);
        continue;
      }
      open = undefined;
      const inner = (l: any[]) =>
        asRun(l, places(entry.taskReferenceName).length);
      out.push({
        ...entry,
        ...(entry.forkTasks ? { forkTasks: entry.forkTasks.map(inner) } : {}),
        ...(entry.decisionCases
          ? {
              decisionCases: Object.fromEntries(
                Object.entries(entry.decisionCases).map(
                  ([k, c]: [string, any]) => [k, inner(c)],
                ),
              ),
            }
          : {}),
        ...(entry.defaultCase ? { defaultCase: inner(entry.defaultCase) } : {}),
      });
    }
    return out.map((e) =>
      e.run && e.body ? loopEntry(e.run, asRun(e.body, depth + 1)) : e,
    );
  };

  // each task made in a run, in the iteration of the pass it ran in
  const tasks: any[] = (execution.tasks ?? []).map((task) => {
    const at = places(task.referenceTaskName).at(-1);
    return at
      ? {
          ...task,
          parentTaskReferenceName: at.run.ref,
          // a loop the server runs has its own count of iterations
          iteration:
            task.taskType === TaskType.DO_WHILE ? task.iteration : at.pass,
        }
      : task;
  });

  const executionStatus = (execution as any).status;
  const stopped = ["FAILED", "TIMED_OUT", "TERMINATED"].includes(
    executionStatus,
  );

  // a repeatUntil gives the code its last check only, so the failure of an earlier one is not seen
  const checks = new Set(
    tasks
      .map((t) => t.workflowTask)
      .filter((loop) => loop?.inputParameters?._items === undefined)
      .flatMap((loop) => loop?.loopOver ?? [])
      .map((entry) => entry.taskReferenceName),
  );
  /**
   * Whether a task failed and the code caught it. A JOIN has a caught failure when its reason
   * (`<name>/<task id> ... completed with errors`) names a task whose failure the code gets.
   */
  const isCaughtFailure = (task: any) =>
    task.status === TaskStatus.COMPLETED_WITH_ERRORS &&
    !isNotThrown(task) &&
    (task.taskType !== TaskType.JOIN ||
      tasks.some(
        (t) =>
          !isNotThrown(t) &&
          task.reasonForIncompletion?.includes(`/${t.taskId} `),
      ));
  // the tasks whose failure the code caught, as their latest attempt
  const caught = [
    ...new Map(
      tasks.map((t) => {
        const ref = definedRef(t);
        return [checks.has(ref) ? ref : t.referenceTaskName, t];
      }),
    ).values(),
  ].filter(isCaughtFailure);

  /** How a run that ended, with no task that failed it, ended: a failure caught may have stopped it. */
  const endOf = (run: Run, members: any[], items: number[]): TaskStatus => {
    const own = members.filter((t) => laneOf(t.workflowTask) === run.lane);
    // the last task the code waited for: runs of a loop in a plain `for` can be drawn as one, and
    // an earlier one of them can have ended by itself
    const lastWaitedFor = own.filter((t) => t.continuation).at(-1);
    if (endedByItself(lastWaitedFor, run.loop)) return TaskStatus.COMPLETED;
    const inLastPass = caught.filter((t) =>
      places(definedRef(t)).some(
        (p) => p.run === run && p.pass === run.lastPass,
      ),
    );
    // the loop gets the failure of another lane from its JOIN, when its body joined the lane
    const inLane = inLastPass.filter(
      (t) => laneOf(t.workflowTask) === run.lane,
    );
    if (inLastPass.some((t) => run.threw?.startsWith(`task ${definedRef(t)} `)))
      return TaskStatus.FAILED;

    const last = own.at(-1);
    const itemsLeft = items.some((n) => run.lastPass < n);
    // a loop in the pass that made another pass after the failure went on, so did this one
    const stoppedHere = inLane.some((t) => {
      const at = places(definedRef(t));
      return at
        .slice(at.findIndex((p) => p.run === run))
        .every((p) => p.pass === p.run.lastPass && !p.run.wentOn);
    });
    return (last && isCaughtFailure(last)) || (itemsLeft && stoppedHere)
      ? TaskStatus.COMPLETED_WITH_ERRORS
      : TaskStatus.COMPLETED;
  };

  // a DO_WHILE task for each run, before the first task it ran
  const before = new Map<number, any[]>();
  runs.forEach((run) => {
    const indexes: number[] = [];
    const passes: number[] = [];
    tasks.forEach((task, index) => {
      const place = places(task.referenceTaskName).find((p) => p.run === run);
      if (place) {
        indexes.push(index);
        passes.push(place.pass);
      }
    });
    if (indexes.length === 0) return;
    const members = indexes.map((i) => tasks[i]);

    // each iteration's output: the tasks of the run and the runs nested in it, by reference
    const output: Record<string, any> = {};
    const add = (pass: number, ref: string, value: any) => {
      output[pass] = { ...(output[pass] ?? {}), [ref]: value };
    };
    members
      .filter((t) => t.parentTaskReferenceName === run.ref)
      .forEach((t) =>
        add(
          places(t.referenceTaskName).at(-1)!.pass,
          t.referenceTaskName,
          t.outputData ?? {},
        ),
      );
    runs
      .filter((inner) => inner.outer === run && inner.outerPass !== undefined)
      .forEach((inner) => add(inner.outerPass!, inner.ref, {}));

    // a step retried after a failure is as its latest attempt; a loop the server runs completes
    // also when a task of its body failed the workflow, so in the run's own lane those count too
    const latest = new Map<string, any>();
    tasks
      .filter((t) =>
        places(
          laneOf(t.workflowTask) === run.lane
            ? definedRef(t)
            : t.referenceTaskName,
        ).some((p) => p.run === run),
      )
      .forEach((t) => latest.set(t.referenceTaskName, t));
    const ended =
      run.left ||
      executionStatus === "COMPLETED" ||
      members.some(
        (t) => t.continuation?.done && laneOf(t.workflowTask) === run.lane,
      );
    // one per item of a forEach; a doWhile has none
    const items = members
      .map((t) => t.workflowTask?.metadata?.loopItems?.[run.loop])
      .filter((n) => typeof n === "number");
    let status = statusOf([...latest.values()].map((t) => t.status));
    if (status === TaskStatus.COMPLETED) {
      if (!ended) {
        status = stopped ? TaskStatus.CANCELED : TaskStatus.IN_PROGRESS;
      } else {
        status = endOf(run, members, items);
      }
    }
    // a forEach that went through its items made one pass per item, also those that called
    // nothing; any other made the passes seen
    const count = Math.max(
      ...passes,
      ...(status === TaskStatus.COMPLETED ? items : []),
    );
    for (let pass = 1; pass <= count; pass++) output[pass] ??= {};
    const first = Math.min(...indexes);
    const starts = members.map((t) => t.startTime).filter((x) => x > 0);
    const synthetic = {
      taskId: `native-loop:${run.ref}`,
      taskType: TaskType.DO_WHILE,
      taskDefName: run.loop,
      referenceTaskName: run.ref,
      status,
      // its iterations are its own passes; where it ran in the outer run is in that run's
      // output (`drawnInParents`, `iterationsHolding`)
      iteration: count,
      ...(run.outer ? { parentTaskReferenceName: run.outer.ref } : {}),
      inputData: {},
      outputData: { iteration: count, ...output },
      workflowTask: loopEntry(run, []),
      seq: tasks[first].seq,
      scheduledTime: tasks[first].scheduledTime,
      startTime: starts.length > 0 ? Math.min(...starts) : 0,
      endTime:
        status === TaskStatus.IN_PROGRESS
          ? 0
          : Math.max(...members.map((t) => t.endTime ?? 0)),
    };
    before.set(first, [...(before.get(first) ?? []), synthetic]);
  });

  return {
    ...execution,
    [SHOWN]: true,
    workflowDefinition: {
      ...definition,
      tasks: asRun(definition.tasks ?? [], 0),
    },
    tasks: tasks.flatMap((task, i) => [...(before.get(i) ?? []), task]),
  };
};
