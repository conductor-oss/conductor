import { TaskStatus, TaskType } from "types";

/**
 * A workflow generated from code (an SDK's native workflow) is drawn as what it ran: the
 * execution's own definition, the tasks in the order the code called them. Plain Java (an if, a
 * switch, a for loop) is code and has no task. A loop of the code (`doWhile`, or a `forEach` whose
 * body is code) has no task on the server either: the entries its passes made are put in a
 * DO_WHILE named after it, each of its tasks in the iteration of the pass it ran in, and the loop
 * gets a DO_WHILE task whose iterations are those passes. The server names the loop as each such
 * task's `parentTaskReferenceName`, and the diagram draws, in the iteration selected, only the
 * tasks that ran in it (`executionMapper`, `drawnInParents`). This is done once, when the
 * execution is fetched; from then on the execution is drawn as any other is.
 */

const SHOWN = "nativeGraphShown";

const loopsOf = (entry: any): string[] =>
  Array.isArray(entry?.metadata?.loops) ? entry.metadata.loops : [];

const passAt = (entry: any, depth: number): number => {
  const pass = entry?.metadata?.passes?.[depth];
  return typeof pass === "number" ? pass : 1;
};

const childLists = (entry: any): any[][] => [
  ...(entry?.forkTasks ?? []),
  ...Object.values(entry?.decisionCases ?? {}),
  entry?.defaultCase ?? [],
  entry?.loopOver ?? [],
];

const nested = (entry: any, out: any[] = []): any[] => {
  childLists(entry).forEach((list) =>
    (list ?? []).forEach((child: any) => {
      out.push(child);
      nested(child, out);
    }),
  );
  return out;
};

type InLoop = {
  loop: string;
  pass: number;
  outer?: string;
  outerPass?: number;
};

/**
 * The loop and pass each task ran in, by reference name: an entry the loop made is in the pass it
 * made it in, and so is everything nested in it (the lanes of a fork it started), whichever pass
 * those ran on.
 */
const passesOf = (list: any[], out: Map<string, InLoop>) => {
  for (const entry of list ?? []) {
    const loops = loopsOf(entry);
    if (loops.length === 0) {
      childLists(entry).forEach((l) => passesOf(l, out));
      continue;
    }
    const depth = loops.length - 1;
    const at: InLoop = {
      loop: loops[depth],
      pass: passAt(entry, depth),
      ...(depth > 0
        ? { outer: loops[depth - 1], outerPass: passAt(entry, depth - 1) }
        : {}),
    };
    out.set(entry.taskReferenceName, at);
    nested(entry).forEach((child) => {
      const inner = loopsOf(child);
      if (inner[inner.length - 1] === at.loop)
        out.set(child.taskReferenceName, at);
    });
  }
};

/** A code loop as a definition's DO_WHILE: its body is every entry its passes made. */
const loopEntry = (name: string, body: any[]) => ({
  name,
  taskReferenceName: name,
  type: TaskType.DO_WHILE,
  inputParameters: {},
  loopCondition: "",
  loopOver: body,
  metadata: { loop: name },
});

/** The run's entries, each stretch a code loop made as that loop's DO_WHILE. */
const asRun = (list: any[], depth: number): any[] => {
  const out: any[] = [];
  let open: { name: string; body: any[] } | undefined;
  for (const entry of list ?? []) {
    const name = loopsOf(entry)[depth];
    if (name !== undefined) {
      if (open?.name !== name) {
        open = { name, body: [] };
        out.push(open);
      }
      open.body.push(entry);
      continue;
    }
    open = undefined;
    const inner = (l: any[]) => asRun(l, loopsOf(entry).length);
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
    e.body && !e.taskReferenceName
      ? loopEntry(e.name, asRun(e.body, depth + 1))
      : e,
  );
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
  if (definition?.metadata?.native == null || (execution as any)[SHOWN]) {
    return execution;
  }
  const inLoop = new Map<string, InLoop>();
  passesOf(definition.tasks ?? [], inLoop);

  // each task of a code loop, in the iteration of the pass it ran in
  const tasks: any[] = (execution.tasks ?? []).map((task) => {
    const at = inLoop.get(task.referenceTaskName);
    return at
      ? {
          ...task,
          parentTaskReferenceName: task.parentTaskReferenceName ?? at.loop,
          iteration: at.pass,
          loopOverTask: true,
        }
      : task;
  });

  // a DO_WHILE task for each code loop that ran, before the first task it ran
  const byLoop = new Map<string, number[]>();
  tasks.forEach((task, index) => {
    const at = inLoop.get(task.referenceTaskName);
    if (at) byLoop.set(at.loop, [...(byLoop.get(at.loop) ?? []), index]);
  });
  const before = new Map<number, any[]>();
  byLoop.forEach((indexes, loop) => {
    const members = indexes.map((i) => tasks[i]);
    const output: Record<string, any> = {};
    members.forEach((t) => {
      output[t.iteration] = {
        ...(output[t.iteration] ?? {}),
        [t.referenceTaskName]: t.outputData ?? {},
      };
    });
    // a forEach knows its passes beforehand: one per item, also those that called nothing
    const items = members
      .map((t) => t.workflowTask?.metadata?.loopItems?.[loop])
      .filter((n) => typeof n === "number");
    const passes = Math.max(...members.map((t) => t.iteration), ...items);
    // a step retried after a failure is as its latest attempt
    const latest = new Map<string, any>();
    members.forEach((t) => latest.set(t.referenceTaskName, t));
    const status = statusOf([...latest.values()].map((t) => t.status));
    const first = Math.min(...indexes);
    const starts = members.map((t) => t.startTime).filter((x) => x > 0);
    const at = inLoop.get(tasks[first].referenceTaskName)!;
    const synthetic = {
      taskId: `native-loop:${loop}`,
      taskType: TaskType.DO_WHILE,
      taskDefName: loop,
      referenceTaskName: loop,
      status,
      iteration: at.outerPass ?? passes,
      loopOverTask: at.outerPass !== undefined,
      ...(at.outer ? { parentTaskReferenceName: at.outer } : {}),
      inputData: {},
      outputData: { iteration: passes, ...output },
      workflowTask: loopEntry(loop, []),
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
