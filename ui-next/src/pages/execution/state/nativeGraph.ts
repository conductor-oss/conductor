import { TaskStatus, TaskType } from "types";

/**
 * A workflow generated from code (an SDK's native workflow) carries the shape of its code in
 * `metadata.native.graph`: every step the code can reach, as a definition's tasks, with its loops
 * as DO_WHILE. When an execution has one, that graph is its definition here, and each task is put
 * on the graph entry it ran (`metadata.graphRef` of the entry it was scheduled from), in the pass of
 * each loop it ran in (`metadata.passes`). This is done once, when the execution is fetched; from
 * then on the execution is drawn as any other is.
 *
 * A loop of the code has no task on the server, as its passes are the code's own: it gets one
 * here, a DO_WHILE whose iterations are those passes.
 */

const SHOWN = "nativeGraphShown";

type Placed = {
  entry: any;
  /** The code loops around the entry, outermost first: DO_WHILE entries with `metadata.loop`. */
  loops: any[];
  /** Inside a DO_WHILE the server runs, which numbers its iterations itself. */
  inServerLoop: boolean;
};

const isCodeLoop = (entry: any): boolean =>
  entry?.type === TaskType.DO_WHILE && entry?.metadata?.loop != null;

const place = (
  list: any[],
  loops: any[],
  inServerLoop: boolean,
  out: Map<string, Placed>,
) => {
  for (const entry of list ?? []) {
    out.set(entry.taskReferenceName, { entry, loops, inServerLoop });
    (entry.forkTasks ?? []).forEach((b: any[]) =>
      place(b, loops, inServerLoop, out),
    );
    Object.values(entry.decisionCases ?? {}).forEach((c: any) =>
      place(c, loops, inServerLoop, out),
    );
    place(entry.defaultCase ?? [], loops, inServerLoop, out);
    if (entry.loopOver) {
      const code = isCodeLoop(entry);
      place(
        entry.loopOver,
        code ? [...loops, entry] : loops,
        inServerLoop || !code,
        out,
      );
    }
  }
};

const refOf = (task: any): string =>
  task.workflowTask?.taskReferenceName ?? task.referenceTaskName;

/** The pass of a code loop a run entry ran in, as the code counted it. */
const passIn = (meta: any = {}, loop: any): number | undefined => {
  const at = (meta.loops ?? []).indexOf(loop.metadata.loop);
  const pass = at < 0 ? undefined : meta.passes?.[at];
  return typeof pass === "number" ? pass : undefined;
};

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
  const graph = definition?.metadata?.native?.graph;
  if (
    !Array.isArray(graph) ||
    graph.length === 0 ||
    (execution as any)[SHOWN]
  ) {
    return execution;
  }
  const placed = new Map<string, Placed>();
  place(graph, [], false, placed);

  // the metadata of the entry each task was scheduled from: the loops and passes it ran in
  const ran: any[] = (execution.tasks ?? []).map(
    (task) => task.workflowTask?.metadata,
  );
  const tasks: any[] = (execution.tasks ?? []).map((task, i) => {
    const at = placed.get(ran[i]?.graphRef);
    if (!at) {
      // a step the graph does not draw: listed, not drawn, and not counted as a step drawn by its name
      return placed.has(refOf(task))
        ? {
            ...task,
            workflowTask: {
              ...task.workflowTask,
              taskReferenceName: `${refOf(task)}__undrawn_${task.seq}`,
            },
          }
        : task;
    }
    const inner = at.loops[at.loops.length - 1];
    const pass = inner && !at.inServerLoop ? passIn(ran[i], inner) : undefined;
    return {
      ...task,
      workflowTask: at.entry,
      ...(pass !== undefined ? { iteration: pass, loopOverTask: true } : {}),
    };
  });

  // a DO_WHILE task for each code loop that ran, before the first task it ran
  const before = new Map<number, any[]>();
  placed.forEach(({ entry: loop, loops: outer }) => {
    if (!isCodeLoop(loop)) return;
    const members: { index: number; pass: number }[] = [];
    tasks.forEach((task, index) => {
      const at = placed.get(refOf(task));
      if (at?.loops.includes(loop)) {
        const pass = passIn(ran[index], loop);
        if (pass !== undefined) members.push({ index, pass });
      }
    });
    if (members.length === 0) return;
    const output: Record<string, any> = {};
    members.forEach(({ index, pass }) => {
      output[pass] = {
        ...(output[pass] ?? {}),
        [refOf(tasks[index])]: tasks[index].outputData ?? {},
      };
    });
    const memberTasks = members.map(({ index }) => tasks[index]);
    // a step retried after a failure is as its latest attempt
    const latest = new Map<string, any>();
    memberTasks.forEach((t) => latest.set(t.referenceTaskName, t));
    const status = statusOf([...latest.values()].map((t) => t.status));
    const passes = Math.max(...members.map((m) => m.pass));
    const first = Math.min(...members.map((m) => m.index));
    const starts = memberTasks.map((t) => t.startTime).filter((x) => x > 0);
    const outerLoop = outer[outer.length - 1];
    const outerPass = outerLoop ? passIn(ran[first], outerLoop) : undefined;
    const synthetic = {
      taskId: `native-loop:${loop.taskReferenceName}`,
      taskType: TaskType.DO_WHILE,
      taskDefName: loop.name,
      referenceTaskName: loop.taskReferenceName,
      status,
      iteration: outerPass ?? passes,
      loopOverTask: outerPass !== undefined,
      inputData: {},
      outputData: { iteration: passes, ...output },
      workflowTask: loop,
      seq: tasks[first].seq,
      scheduledTime: tasks[first].scheduledTime,
      startTime: starts.length > 0 ? Math.min(...starts) : 0,
      endTime:
        status === TaskStatus.IN_PROGRESS
          ? 0
          : Math.max(...memberTasks.map((t) => t.endTime ?? 0)),
    };
    before.set(first, [...(before.get(first) ?? []), synthetic]);
  });

  return {
    ...execution,
    [SHOWN]: true,
    workflowDefinition: { ...definition, tasks: graph },
    tasks: tasks.flatMap((task, i) => [...(before.get(i) ?? []), task]),
  };
};
