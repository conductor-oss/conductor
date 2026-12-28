import { describe, expect, it } from "vitest";
import { TaskStatus, TaskType } from "types";
import {
  executionTasksToStatusMap,
  executionToWorkflowDef,
  iterationsHolding,
} from "./executionMapper";
import { withNativeGraph } from "./nativeGraph";

/**
 * Random programs of loops of the code, loops the server runs and forks, run by a small model of
 * the engine that stops anywhere. The model knows what each loop did; the drawing has to say the
 * same from the entries and tasks alone. Each loop has a name of its own: two runs in a row of one
 * loop, the first of a single pass, cannot be told apart from the entries.
 */

const random = (seed: number) => () => {
  seed = (seed + 0x6d2b79f5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};

type Node =
  | { kind: "call"; name: string }
  | { kind: "server"; name: string; items: number }
  | { kind: "loop"; name: string; passes: number; items?: number; body: Node[] }
  | { kind: "fork"; name: string; lanes: Node[][] };

type LoopRun = {
  kind: "loop";
  items?: number;
  ended: boolean;
  tasks: any[];
  lastPass: number;
};
type Around = { run: LoopRun; name: string; pass: number }[];

const program = (seed: number) => {
  const r = random(seed);
  const int = (n: number) => Math.floor(r() * n);
  let names = 0;
  const body = (depth: number, min: number): Node[] =>
    Array.from({ length: min + int(2) }, () => node(depth));
  const node = (depth: number): Node => {
    const k = depth >= 3 ? int(5) : int(10);
    const name = `n${++names}`;
    if (k < 4) return { kind: "call", name };
    if (k === 4) return { kind: "server", name, items: 1 + int(4) };
    if (k < 9) {
      const passes = 1 + int(4);
      return {
        kind: "loop",
        name,
        passes,
        items: r() < 0.6 ? passes : undefined,
        body: body(depth + 1, 1),
      };
    }
    return {
      kind: "fork",
      name,
      lanes: [body(depth + 1, 1), body(depth + 1, 1)],
    };
  };

  const used = new Map<string, number>();
  const refOf = (name: string) => {
    const n = (used.get(name) ?? 0) + 1;
    used.set(name, n);
    return n === 1 ? name : `${name}_${n}`;
  };
  const truth = new Map<any, Around>();
  const runs = new Set<LoopRun>();
  const stop = r() < 0.6 ? 0.06 : 0;
  let stuck = false;
  let failed = false;

  /** Runs one lane; its tasks in order, and whether it got to its end. */
  const runLane = (nodes: Node[], lane: string, around: Around, out: any[]) => {
    const tasks: any[] = [];
    let live = true;
    const add = (
      ref: string,
      name: string,
      type: string,
      at: Around,
      list: any[],
      more: any = {},
      over: any = {},
    ) => {
      const items = Object.fromEntries(
        at.filter((a) => a.run.items).map((a) => [a.name, a.run.items]),
      );
      const entry = {
        name,
        taskReferenceName: ref,
        type,
        inputParameters: {},
        metadata: {
          lane,
          site: `W:${name}`,
          ...(at.length > 0
            ? {
                loops: at.map((a) => a.name),
                passes: at.map((a) => a.pass),
                loopItems: items,
              }
            : {}),
        },
        ...more,
      };
      list.push(entry);
      const task = {
        referenceTaskName: ref,
        taskDefName: name,
        taskType: type,
        workflowTask: entry,
        status: TaskStatus.COMPLETED,
        iteration: 0,
        retryCount: 0,
        inputData: {},
        outputData: {},
        ...over,
      };
      tasks.push(task);
      truth.set(task, at);
      at.forEach((a) => {
        a.run.tasks.push(task);
        a.run.lastPass = a.pass;
      });
      return task;
    };

    const walk = (list: Node[], at: Around, into: any[]) => {
      for (const n of list) {
        if (!live) return;
        if (n.kind === "call") {
          // some passes skip a call, as an `if` does
          if (at.length > 0 && r() < 0.3) continue;
          const ref = refOf(n.name);
          const over: any = {};
          const dice = r();
          if (dice < stop) {
            live = false;
            const how = int(3);
            if (how === 0) over.status = TaskStatus.IN_PROGRESS;
            if (how === 2 && lane === "main") {
              over.status = TaskStatus.FAILED_WITH_TERMINAL_ERROR;
              failed = true;
            }
            stuck = true;
          } else if (dice > 0.9) {
            // a first attempt that failed, then this one
            const first = add(
              ref,
              n.name,
              "SIMPLE",
              at,
              [],
              {},
              {
                status: TaskStatus.FAILED,
              },
            );
            over.retryCount = 1;
            const task = add(ref, n.name, "SIMPLE", at, into, {}, over);
            first.workflowTask = task.workflowTask;
            continue;
          }
          add(ref, n.name, "SIMPLE", at, into, {}, over);
        } else if (n.kind === "server") {
          const ref = refOf(n.name);
          const body = {
            name: "step",
            taskReferenceName: `${ref}_task`,
            type: "SIMPLE",
            inputParameters: {},
          };
          const passes = Array.from({ length: n.items }, (_, i) => i + 1);
          add(
            ref,
            n.name,
            TaskType.DO_WHILE,
            at,
            into,
            { loopOver: [body] },
            {
              loopOverTask: true,
              iteration: n.items,
              outputData: {
                iteration: n.items,
                ...Object.fromEntries(
                  passes.map((p) => [p, { [`${ref}_task`]: {} }]),
                ),
              },
            },
          );
          passes.forEach((p) => {
            const task = {
              referenceTaskName: `${ref}_task__${p}`,
              taskType: "SIMPLE",
              workflowTask: body,
              status: TaskStatus.COMPLETED,
              iteration: p,
              loopOverTask: true,
              outputData: {},
            };
            tasks.push(task);
            truth.set(task, at);
          });
        } else if (n.kind === "loop") {
          const run: LoopRun = {
            kind: "loop",
            items: n.items,
            ended: false,
            tasks: [],
            lastPass: 0,
          };
          runs.add(run);
          for (let pass = 1; pass <= n.passes && live; pass++) {
            walk(n.body, [...at, { run, name: n.name, pass }], into);
          }
          run.ended = live;
        } else {
          const ref = refOf(n.name);
          const forkTasks: any[][] = n.lanes.map(() => []);
          add(ref, n.name, TaskType.FORK_JOIN, at, into, { forkTasks });
          const join = add(`${ref}_join`, "join", TaskType.JOIN, at, into);
          const lanes = n.lanes.map((l, i) =>
            runLane(l, `${ref}.${i}`, at, forkTasks[i]),
          );
          const queues = lanes.map((l) => [...l.tasks]);
          while (queues.some((q) => q.length > 0)) {
            const ready = queues.filter((q) => q.length > 0);
            tasks.push(ready[int(ready.length)].shift());
          }
          if (lanes.some((l) => !l.live)) {
            join.status = TaskStatus.IN_PROGRESS;
            live = false;
          }
        }
      }
    };
    walk(nodes, around, out);
    if (live) {
      const last = tasks
        .filter((t) => t.workflowTask.metadata?.lane === lane)
        .at(-1);
      if (last) last.continuation = { endTime: 1, done: true };
    }
    return { tasks, live };
  };

  const entries: any[] = [];
  const main = runLane(body(0, 2), "main", [], entries);
  const status = failed ? "FAILED" : stuck ? "RUNNING" : "COMPLETED";
  main.tasks.forEach((t, i) => {
    t.taskId = `t-${i + 1}`;
    t.seq = i + 1;
    t.startTime = i + 1;
    t.endTime = i + 1;
  });
  return { entries, tasks: main.tasks, status, truth, runs };
};

const inside = (list: any[] = []): string[] =>
  list.flatMap((e) => [
    e.taskReferenceName,
    ...(e.forkTasks ?? []).flatMap(inside),
    ...inside(e.loopOver),
  ]);

describe("random programs", () => {
  const SEEDS = 400;
  const MOST_TASKS = 80;
  it("are drawn as what each loop did", () => {
    let loops = 0;
    let unfinished = 0;
    const wrong: string[] = [];
    for (let seed = 1; seed <= SEEDS; seed++) {
      const { entries, tasks, status, truth, runs } = program(seed);
      if (tasks.length > MOST_TASKS) continue;
      const same = (what: string, drawn: unknown, ran: unknown) => {
        if (JSON.stringify(drawn) !== JSON.stringify(ran)) {
          wrong.push(
            `seed ${seed}, ${what}: drawn ${JSON.stringify(drawn)}, ran ${JSON.stringify(ran)}`,
          );
        }
      };
      const shown: any = withNativeGraph({
        status,
        workflowDefinition: { metadata: { native: {} }, tasks: entries },
        tasks,
      } as any);
      const byId = new Map<string, any>(
        shown.tasks.map((t: any) => [t.taskId, t]),
      );
      const byRef = new Map<string, any>(
        shown.tasks.map((t: any) => [t.referenceTaskName, t]),
      );
      const loopTaskOf = new Map<LoopRun, any>();

      tasks.forEach((task: any) => {
        const at = truth.get(task)!;
        const ref = task.referenceTaskName;
        // a link selects the pass of every loop around the task, and draws it
        const held = iterationsHolding(shown.tasks, byId.get(task.taskId));
        same(
          `passes around ${ref}`,
          held.map((h) => h.selectedIteration),
          at.map((a) => a.pass),
        );
        held.slice(0, at.length).forEach((h, i) => {
          const loop = byRef.get(h.doWhileTaskReferenceName);
          const known = loopTaskOf.get(at[i].run) ?? loop;
          same(
            `the loop around ${ref}`,
            loop.referenceTaskName,
            known.referenceTaskName,
          );
          loopTaskOf.set(at[i].run, loop);
        });
        const [def] = executionToWorkflowDef(shown, [], held);
        const drawn = inside((def as any).tasks);
        same(
          `${ref} is on the diagram`,
          drawn.includes(task.workflowTask.taskReferenceName),
          true,
        );
      });
      same(
        "boxes, one per run",
        new Set(loopTaskOf.values()).size,
        loopTaskOf.size,
      );

      const map: any = executionTasksToStatusMap(shown.tasks);
      runs.forEach((run) => {
        const loop = loopTaskOf.get(run);
        if (!loop) return;
        const latest = new Map(
          run.tasks.map((t) => [t.referenceTaskName, t.status]),
        );
        const states = [...latest.values()];
        const ran = states.includes(TaskStatus.IN_PROGRESS)
          ? TaskStatus.IN_PROGRESS
          : states.includes(TaskStatus.FAILED_WITH_TERMINAL_ERROR)
            ? TaskStatus.FAILED_WITH_TERMINAL_ERROR
            : run.ended
              ? TaskStatus.COMPLETED
              : status === "FAILED"
                ? TaskStatus.CANCELED
                : TaskStatus.IN_PROGRESS;
        loops++;
        if (!run.ended) unfinished++;
        const ref = loop.referenceTaskName;
        same(`status of ${ref}`, loop.status, ran);
        same(
          `iterations of ${ref}`,
          loop.iteration,
          run.ended && run.items ? run.items : run.lastPass,
        );
        same(`${ref} is in no server loop`, map[ref].parentLoop == null, true);
      });
      tasks
        .filter((t: any) => /_task__\d+$/.test(t.referenceTaskName))
        .forEach((t: any) => {
          const ref = t.workflowTask.taskReferenceName;
          same(
            `the loop of ${ref}`,
            map[ref].parentLoop?.referenceTaskName,
            ref.replace(/_task$/, ""),
          );
        });
    }
    expect(wrong).toEqual([]);
    // the programs are not trivial
    expect(loops).toBeGreaterThan(SEEDS / 2);
    expect(unfinished).toBeGreaterThan(SEEDS / 20);
  });
});
