import { MAX_EXPAND_TASKS } from "components/features/flow/nodes/constants";
import _curry from "lodash/curry";
import _findLast from "lodash/findLast";
import _first from "lodash/first";
import _path from "lodash/fp/path";
import _identity from "lodash/identity";
import _mapValues from "lodash/mapValues";
import _nth from "lodash/nth";
import _omit from "lodash/omit";
import _pick from "lodash/pick";
import _xor from "lodash/xor";
import {
  DoWhileSelection,
  ExecutedData,
  Execution,
  ExecutionTask,
  TaskDef,
  TaskStatus,
  TaskType,
} from "types";
import {
  DynamicForkRelations,
  StatusMap,
  TypeStatusMap,
} from "./StatusMapTypes";
import { heldReason } from "../held";
import { detachedTasksByParent } from "./detachedTasks";
import { TaskDefExecutionContext, WorkflowDefExecutionContext } from "./types";

export const relatedNamesToTaskDef = (
  names: string[],
  executionTasks: ExecutionTask[],
  parentTaskReferenceName: string,
) => {
  const relationTasks = names.map((tn) =>
    executionTasks.find((t) => t.workflowTask.taskReferenceName === tn),
  );
  const taskWithSiblings = names.reduce(
    (tnAcc, tn) => ({
      ...tnAcc,
      [tn]: {
        siblings: relationTasks,
        parentTaskReferenceName,
      },
    }),
    {},
  );
  return taskWithSiblings;
};

const refOf = (task?: ExecutionTask) => task?.workflowTask?.taskReferenceName;

/**
 * The reference of the DO_WHILE whose body holds each task, by the task's reference in the
 * definition: in it directly, or in its forks (dynamic ones too) and switches. A task of a loop
 * nested in it is in the nested one. This is what the definition says, so it does not depend on
 * which loops ran before the task.
 */
const loopsByBody = (executionTasks: ExecutionTask[] = []) => {
  const holder = new Map<string, string>();
  const forkOf = new Map<string, string>();
  const read = new Set<string>();
  const hold = (list: TaskDef[] = [], loop: string) =>
    list.forEach((entry) => {
      holder.set(entry.taskReferenceName, loop);
      const body = entry as Partial<TaskDef>;
      (body.forkTasks ?? []).forEach((lane) => hold(lane as TaskDef[], loop));
      Object.values(body.decisionCases ?? {}).forEach((c) =>
        hold(c as TaskDef[], loop),
      );
      hold(body.defaultCase, loop);
      if (entry.type === TaskType.DO_WHILE) {
        hold(body.loopOver, entry.taskReferenceName);
      }
    });
  executionTasks.forEach((task) => {
    const ref = refOf(task);
    if (!ref) return;
    if (task.taskType === TaskType.DO_WHILE && !read.has(ref)) {
      read.add(ref);
      hold((task.workflowTask as Partial<TaskDef>).loopOver, ref);
    }
    if (task.workflowTask.type === TaskType.FORK_JOIN_DYNAMIC) {
      (task.inputData?.forkedTaskDefs ?? []).forEach((d: TaskDef) =>
        forkOf.set(d.taskReferenceName, ref),
      );
    }
  });
  return (ref?: string): string | undefined => {
    const seen = new Set<string>();
    let at = ref;
    while (at && !holder.has(at) && !seen.has(at)) {
      seen.add(at);
      at = forkOf.get(at);
    }
    return at ? holder.get(at) : undefined;
  };
};

type StatusMapTupleAcumulator = [
  StatusMap,
  Record<string, DynamicForkRelations>,
];
export const executionTasksToStatusMap = (
  // Executions can come back without a `tasks` field (e.g. a workflow that has
  // not started running any tasks yet); treat that as an empty list.
  executionTasks: ExecutionTask[] = [],
) => {
  const loopHolding = loopsByBody(executionTasks);
  // the latest run so far of each loop: a loop nested in another runs once per iteration of it
  const loopTasks = new Map<string, ExecutionTask>();
  const [statusMap] = executionTasks.reduce(
    (
      [acc, related]: StatusMapTupleAcumulator,
      task: ExecutionTask,
    ): StatusMapTupleAcumulator => {
      const loopOver = acc[task.workflowTask.taskReferenceName]?.loopOver || [];
      let newRelated = related;
      if (task.workflowTask.type === TaskType.FORK_JOIN_DYNAMIC) {
        newRelated = {
          ...related,
          ...relatedNamesToTaskDef(
            task.inputData?.forkedTasks || [],
            executionTasks,
            task.workflowTask.taskReferenceName,
          ),
        };
      }

      const parentLoop = loopTasks.get(
        loopHolding(task.workflowTask.taskReferenceName) ?? "",
      );
      if (task.taskType === TaskType.DO_WHILE) {
        loopTasks.set(task.workflowTask.taskReferenceName, task);
      }

      return [
        {
          ...acc,
          [task.workflowTask.taskReferenceName]: {
            ...task,
            loopOver: loopOver.concat(task),
            related: related[task.workflowTask.taskReferenceName],
            parentLoop: task.loopOverTask ? parentLoop : undefined,
          },
        } as Record<string, TypeStatusMap>,
        newRelated,
      ];
    },
    [{}, {}],
  );
  return statusMap;
};

const extractFirstTaskReferenceName = (tasks: TaskDef[]) => {
  const firstTask = _first(tasks);
  return firstTask == null ? "no_task" : firstTask.taskReferenceName;
};

const entireCollapsedStatus = (
  executionTask: TypeStatusMap,
  firstTaskExecutionDataRaw: Pick<
    TypeStatusMap,
    "status" | "executed" | "loopOver"
  >,
  statusMap: StatusMap,
  returnStatusArray = false,
) => {
  const forkedTaskDefs: TaskDef[] =
    _path("inputData.forkedTaskDefs", executionTask) ?? [];
  const collapsedTaskRefNames = forkedTaskDefs
    ? forkedTaskDefs.map((item) => item.taskReferenceName)
    : [];
  const collapsedTasksStatus =
    collapsedTaskRefNames.map((item) => statusMap[item]?.status) ?? [];
  if (returnStatusArray) {
    return collapsedTasksStatus;
  }
  if (collapsedTasksStatus.includes(TaskStatus.FAILED)) {
    return TaskStatus.FAILED;
  } else if (collapsedTasksStatus.includes(TaskStatus.TIMED_OUT)) {
    return TaskStatus.TIMED_OUT;
  } else if (collapsedTasksStatus.includes(TaskStatus.SKIPPED)) {
    return TaskStatus.SKIPPED;
  } else if (collapsedTasksStatus.includes(TaskStatus.CANCELED)) {
    return TaskStatus.CANCELED;
  } else {
    return firstTaskExecutionDataRaw.status;
  }
};

/** Where held code would continue: a pseudo step drawn right after the task it paused on. */
const withHeldSteps = (
  tasks: TaskDefExecutionContext[],
): TaskDefExecutionContext[] =>
  tasks.flatMap((task) =>
    task.executionData?.held
      ? [
          task,
          {
            name: "Waiting for compatible code",
            taskReferenceName: `${task.taskReferenceName}__held`,
            type: TaskType.HELD_STEP,
            executionData: {
              status: TaskStatus.IN_PROGRESS,
              executed: false,
              attempts: 0,
              held: task.executionData.held,
              pausedOn: task.taskReferenceName,
            },
          } as TaskDefExecutionContext,
        ]
      : [task],
  );

export const taskStatusUpdater = (
  tasks: TaskDef[] = [],
  statusMap: StatusMap,
  expandDynamic: string[],
  sideTasks: Record<string, ExecutionTask[]> = {},
  /** Why the run is held, if it is: at the one continuation it has leased. */
  held?: string,
): TaskDefExecutionContext[] => {
  const updated = tasks.map((task) => {
    const { type, taskReferenceName } = task;
    const executionTask = statusMap[taskReferenceName];

    const executionDataRaw = _pick(
      executionTask || {
        status: TaskStatus.PENDING,
        executed: false,
        loopOver: [],
      },
      ["status", "executed", "loopOver"],
    );
    const executionData: ExecutedData = {
      status: executionDataRaw.status as TaskStatus,
      executed: executionDataRaw.executed,
      attempts: executionDataRaw.loopOver.length,
      outputData: executionTask?.outputData,
      parentLoop: executionTask?.parentLoop,
      sideTasks: sideTasks[taskReferenceName],
      held: executionTask?.continuation?.leased ? held : undefined,
    };

    if (type === TaskType.FORK_JOIN) {
      const forkTasks: Array<TaskDefExecutionContext[]> = (
        task.forkTasks || []
      ).map((taa) =>
        taskStatusUpdater(taa, statusMap, expandDynamic, sideTasks, held),
      );
      return {
        ...task,
        forkTasks,
        executionData,
      } as TaskDefExecutionContext;
    } else if (type === TaskType.DECISION || type === TaskType.SWITCH) {
      const decisionCases: Record<string, TaskDefExecutionContext[]> =
        _mapValues(task.decisionCases, (decisionTasks: TaskDef[]) =>
          taskStatusUpdater(
            decisionTasks,
            statusMap,
            expandDynamic,
            sideTasks,
            held,
          ),
        );
      return {
        ...task,
        decisionCases,
        defaultCase: taskStatusUpdater(
          task.defaultCase!,
          statusMap,
          expandDynamic,
          sideTasks,
          held,
        ),
        executionData,
      } as TaskDefExecutionContext;
    } else if (type === TaskType.DO_WHILE) {
      const loopOver = taskStatusUpdater(
        task.loopOver!,
        statusMap,
        expandDynamic,
        sideTasks,
        held,
      );
      // the loop's count is the iterations it ran
      const iterations =
        executionTask?.outputData?.iteration ?? executionTask?.iteration;
      return {
        ...task,
        loopOver,
        executionData:
          typeof iterations === "number" && iterations > 0
            ? { ...executionData, attempts: iterations }
            : executionData,
      } as TaskDefExecutionContext;
    } else if (
      type === TaskType.FORK_JOIN_DYNAMIC &&
      executionData.status !== TaskStatus.PENDING
    ) {
      const doesNotRequireCollapse =
        (executionTask!.inputData?.forkedTaskDefs || []).length <
        MAX_EXPAND_TASKS;

      if (expandDynamic.includes(taskReferenceName) || doesNotRequireCollapse) {
        const forkTasks: Array<TaskDefExecutionContext[]> = taskStatusUpdater(
          executionTask!.inputData!.forkedTaskDefs,
          statusMap,
          expandDynamic,
        ).map((t: TaskDefExecutionContext) => [t]);
        return {
          ...task,
          forkTasks,
          joinOn: executionTask?.inputData?.forkedTasks,
          executionData: {
            ...executionData,
            ...(doesNotRequireCollapse ? {} : { collapsed: false }),
          },
        } as TaskDefExecutionContext;
      }

      const firstTaskReferenceName = extractFirstTaskReferenceName(
        executionTask!.inputData!.forkedTaskDefs,
      );

      const firstTaskExecutionDataRaw = _pick(
        statusMap[firstTaskReferenceName] || {
          status: TaskStatus.PENDING,
          executed: false,
        },
        ["status", "executed", "loopOver"],
      );

      const firstTaskExecutionData = {
        status: entireCollapsedStatus(
          executionTask,
          firstTaskExecutionDataRaw,
          statusMap,
        ),
        executed: firstTaskExecutionDataRaw?.executed,
        attempts: firstTaskExecutionDataRaw?.loopOver?.length,
      };
      return {
        ...task,
        forkTasks: [
          [
            {
              type: "FORK_JOIN_COLLAPSED" as TaskType,
              taskReferenceName: firstTaskReferenceName,
              executionData: {
                ...firstTaskExecutionData,
                collapsedTasks: executionTask?.inputData?.forkedTaskDefs,
                parentTaskReferenceName: task.taskReferenceName,
                collapsedTasksStatus: entireCollapsedStatus(
                  executionTask,
                  firstTaskExecutionDataRaw,
                  statusMap,
                  true,
                ),
              },
            },
          ],
        ],
        executionData: {
          ...executionData,
          collapsed: true,
        },
      } as TaskDefExecutionContext;
    } else if (type === TaskType.SIMPLE) {
      return {
        ...task,
        executionData: {
          ...executionData,
          domain: executionTask?.domain,
        },
      } as TaskDefExecutionContext;
    } else if (type === TaskType.TASK_SUMMARY) {
      return {
        ...task,
        executionData: {
          ...executionData,
          summary: executionTask?.outputData?.summary,
        },
      } as TaskDefExecutionContext;
    }
    return {
      ...task,
      executionData,
    } as TaskDefExecutionContext;
  });
  return withHeldSteps(updated);
};

const getTasksOfCurrentIteration = (
  selectedIteration: number,
  selectedDowhileRef?: string,
  statusMap: StatusMap = {},
) => {
  let result = [];
  for (const key in statusMap) {
    if (
      Object.prototype.hasOwnProperty.call(statusMap, key) &&
      statusMap[key]["iteration"] === selectedIteration
    ) {
      result.push({ taskRefName: key, taskType: statusMap[key].taskType });
    }
  }
  if (selectedDowhileRef) {
    result = result.filter((item) => item.taskType !== TaskType.DO_WHILE);
  }
  return result?.map((item) => item.taskRefName);
};

export const doWhileSelectionForStatusMap = (
  doWhileSelection?: DoWhileSelection[],
  statusMap?: StatusMap,
) => {
  const [keysToOmmit, finalMapArray] = doWhileSelection
    ? doWhileSelection.reduce<
        [keysToOmmit: string[], finalMapArray: Omit<any, string>[]]
      >(
        (acc, item) => {
          const doWhileTask = statusMap![item?.doWhileTaskReferenceName];

          const { outputData } = doWhileTask;
          const taskReferencesForIteration = Object.keys(
            _path(item?.selectedIteration, outputData) || {},
          );

          const allReferences = Array.from(
            new Set(
              Object.values(outputData ?? {}).flatMap((obj) =>
                Object.keys(obj ?? {}),
              ),
            ),
          );

          // an iteration known to have run nothing has an empty output
          const ranNothing =
            outputData?.[item?.selectedIteration] != null &&
            taskReferencesForIteration.length === 0;

          // if tasksReferencesForIteration is there, use it. if not, we have get the tasks of currentIteration from the statusMap using getTasksOfCurrentIteration()
          const updatedTaskReferenceForIteration =
            ranNothing || taskReferencesForIteration.length > 0
              ? taskReferencesForIteration
              : getTasksOfCurrentIteration(
                  item?.selectedIteration,
                  item?.doWhileTaskReferenceName,
                  statusMap,
                );

          const updatedStatusMap = updatedTaskReferenceForIteration.reduce(
            (acc: any, taskReferenceName: string) => {
              const currentAssociatedTask = statusMap![taskReferenceName];

              const loopOverForAssociatedTask = currentAssociatedTask?.loopOver;
              const maybeParentLoop = currentAssociatedTask?.parentLoop;
              // the task of this iteration; or, when the iteration's output names a task by its
              // own reference (a loop of code's, whose `iteration` is its own count), that task;
              // the latest of its attempts
              const taskForIterationNumber =
                _findLast(
                  loopOverForAssociatedTask,
                  (task: Partial<TaskDef>) =>
                    task.iteration === item?.selectedIteration,
                ) ??
                _findLast(
                  loopOverForAssociatedTask,
                  (task: Partial<ExecutionTask>) =>
                    task.referenceTaskName === taskReferenceName,
                );

              return {
                ...acc,
                [taskReferenceName]: {
                  ...taskForIterationNumber,
                  loopOver: loopOverForAssociatedTask,
                  parentLoop: maybeParentLoop,
                },
              };
            },
            {},
          );
          const keysToRemove = _xor(
            updatedTaskReferenceForIteration,
            allReferences,
          );
          const latestMap = _omit(updatedStatusMap, keysToRemove);

          return [
            [...acc[0], ...keysToRemove],
            [...acc[1], latestMap],
          ];
        },

        [[], []],
      )
    : [[], []];
  const latestMap = _omit(statusMap, keysToOmmit);
  // Spreads finalMap as arguments to the Object.assign call
  return Object.assign({}, latestMap, ...(finalMapArray ?? []));
};

const updateStatusMapWithLatestRetryCount = (
  statusMap: StatusMap,
  selectedTask: ExecutionTask,
) => {
  const { retryCount, referenceTaskName } = selectedTask;
  const currentTaskLoopOverFromMap =
    statusMap[referenceTaskName]?.loopOver ?? [];

  const currentTaskWithUpdatedRetryCount =
    _nth(
      currentTaskLoopOverFromMap?.filter(
        (item) => item.retryCount === retryCount,
      ),
      0,
    ) ?? {};

  const updatedStatusMap = {
    ...statusMap,
    [referenceTaskName]: {
      ...currentTaskWithUpdatedRetryCount,
      loopOver: currentTaskLoopOverFromMap,
    },
  };
  return updatedStatusMap;
};

/** A DO_WHILE task's passes: the numbered entries of its output, each naming what ran in it. */
const passesOf = (loopTask?: ExecutionTask): Map<number, string[]> => {
  const passes = new Map<number, string[]>();
  Object.entries(loopTask?.outputData ?? {}).forEach(([key, value]) => {
    const pass = Number(key);
    if (Number.isInteger(pass) && value != null && typeof value === "object") {
      passes.set(pass, Object.keys(value));
    }
  });
  return passes;
};

/** The tasks that name each DO_WHILE as their parent, by the DO_WHILE's reference. */
const namedByParent = (executionTasks: ExecutionTask[] = []) => {
  const byParent = new Map<string, Set<string>>();
  executionTasks.forEach((task) => {
    const parent = task.parentTaskReferenceName;
    if (!parent) return;
    const named = byParent.get(parent) ?? new Set<string>();
    named.add(task.referenceTaskName);
    byParent.set(parent, named);
  });
  return byParent;
};

const loopTaskOf = (executionTasks: ExecutionTask[] = [], ref: string) =>
  executionTasks.find(
    (t) => t.taskType === TaskType.DO_WHILE && t.referenceTaskName === ref,
  );

/** The last pass that ran something. */
const lastRan = (passes?: Map<number, string[]>): number | undefined => {
  const ran = [...(passes ?? [])].filter(([, refs]) => refs.length > 0);
  return ran.length > 0 ? Math.max(...ran.map(([pass]) => pass)) : undefined;
};

/** The iteration a DO_WHILE drawn by `drawnInParents` shows when none is selected. */
export const lastPassOf = (
  executionTasks: ExecutionTask[] = [],
  ref: string,
): number | undefined => lastRan(passesOf(loopTaskOf(executionTasks, ref)));

/**
 * A DO_WHILE whose `loopOver` entries are tasks that name it as their parent
 * (`parentTaskReferenceName`) draws, in the iteration selected (the last that ran something when none is), only
 * the entries whose task ran in that iteration, as its task's output for the iteration names
 * them: a pass of a loop of code runs what its code called, not a fixed body. A loop nested in it
 * is such an entry too, in the iteration it ran in, and draws its own iteration selected the same
 * way. A DO_WHILE whose entries name no parent, as a definition's loops' do not, is drawn as it is
 * defined.
 */
const drawnInParents = (
  tasks: TaskDef[] = [],
  executionTasks: ExecutionTask[] = [],
  doWhileSelection: DoWhileSelection[] = [],
): TaskDef[] => {
  const byParent = namedByParent(executionTasks);
  if (byParent.size === 0) return tasks;
  const draw = (list: TaskDef[] = []): TaskDef[] =>
    list.map((entry) => {
      const named =
        entry.type === TaskType.DO_WHILE
          ? byParent.get(entry.taskReferenceName)
          : undefined;
      const passes = entry.loopOver?.some((e) =>
        named?.has(e.taskReferenceName),
      )
        ? passesOf(loopTaskOf(executionTasks, entry.taskReferenceName))
        : undefined;
      const selected =
        doWhileSelection.find(
          (s) => s.doWhileTaskReferenceName === entry.taskReferenceName,
        )?.selectedIteration ?? lastRan(passes);
      const ranInSelected = new Set(
        selected === undefined ? [] : (passes?.get(selected) ?? []),
      );
      const loopOver =
        passes && entry.loopOver
          ? entry.loopOver.filter((e) => ranInSelected.has(e.taskReferenceName))
          : entry.loopOver;
      return {
        ...entry,
        ...(entry.forkTasks ? { forkTasks: entry.forkTasks.map(draw) } : {}),
        ...(entry.decisionCases
          ? {
              decisionCases: Object.fromEntries(
                Object.entries(entry.decisionCases).map(([k, c]) => [
                  k,
                  draw(c as TaskDef[]),
                ]),
              ),
            }
          : {}),
        ...(entry.defaultCase ? { defaultCase: draw(entry.defaultCase) } : {}),
        ...(loopOver ? { loopOver: draw(loopOver) } : {}),
      } as TaskDef;
    });
  return draw(tasks);
};

/** The entries of a list, and of the forks and switches in it, but not of the loops in it. */
const callsIn = (list: TaskDef[] = []): TaskDef[] =>
  list.flatMap((entry) => [
    entry,
    ...(entry.type === TaskType.DO_WHILE
      ? []
      : [
          ...(entry.forkTasks ?? []).flatMap(callsIn),
          ...Object.values(entry.decisionCases ?? {}).flatMap((c) =>
            callsIn(c as TaskDef[]),
          ),
          ...callsIn(entry.defaultCase ?? []),
        ]),
  ]);

/**
 * The count of each call in a DO_WHILE drawn by `drawnInParents`, by entry reference: the
 * iterations of the loop it ran in, as a definition's task in a loop counts the iterations it ran
 * in. Each entry there is one call, so a call of the code ran in an iteration when the loop's
 * output for it names an entry made by the same call (the same `metadata.site`).
 */
const timesRanInLoops = (
  tasks: TaskDef[] = [],
  executionTasks: ExecutionTask[] = [],
): Map<string, number> => {
  const byParent = namedByParent(executionTasks);
  const counts = new Map<string, number>();
  if (byParent.size === 0) return counts;
  // a call that has no task did not run (the call a case not taken would have made): no count
  const ran = new Set(executionTasks.map((t) => t.referenceTaskName));
  const visit = (list: TaskDef[] = []) =>
    list.forEach((entry) => {
      const named = byParent.get(entry.taskReferenceName);
      if (
        entry.type === TaskType.DO_WHILE &&
        entry.loopOver?.some((e) => named?.has(e.taskReferenceName))
      ) {
        const passes = [
          ...passesOf(
            loopTaskOf(executionTasks, entry.taskReferenceName),
          ).values(),
        ];
        const bySite = new Map<string, TaskDef[]>();
        callsIn(entry.loopOver).forEach((e) => {
          // a loop's count is its own iterations
          if (e.type === TaskType.DO_WHILE) return;
          const site = (e as { metadata?: { site?: string } }).metadata?.site;
          if (!site) return;
          const key = `${e.type}@${site}`;
          bySite.set(key, [...(bySite.get(key) ?? []), e]);
        });
        bySite.forEach((same) => {
          const refs = new Set(same.map((e) => e.taskReferenceName));
          const iterations = passes.filter((ran) =>
            ran.some((ref) => refs.has(ref)),
          ).length;
          same
            .filter((e) => ran.has(e.taskReferenceName))
            .forEach((e) => counts.set(e.taskReferenceName, iterations));
        });
      }
      [
        ...(entry.forkTasks ?? []),
        ...Object.values(entry.decisionCases ?? {}),
        entry.defaultCase ?? [],
        entry.loopOver ?? [],
      ].forEach((l) => visit(l as TaskDef[]));
    });
  visit(tasks);
  return counts;
};

/** `drawn` with each call's count from `timesRanInLoops` as its attempts. */
const withTimesRan = (
  drawn: TaskDefExecutionContext[],
  counts: Map<string, number>,
): TaskDefExecutionContext[] =>
  counts.size === 0
    ? drawn
    : drawn.map((entry) => {
        const times = counts.get(entry.taskReferenceName);
        const each = (l: TaskDefExecutionContext[]) => withTimesRan(l, counts);
        return {
          ...entry,
          ...(times != null && entry.executionData
            ? { executionData: { ...entry.executionData, attempts: times } }
            : {}),
          ...(entry.forkTasks
            ? {
                forkTasks: (entry.forkTasks as TaskDefExecutionContext[][]).map(
                  each,
                ),
              }
            : {}),
          ...(entry.decisionCases
            ? {
                decisionCases: Object.fromEntries(
                  Object.entries(entry.decisionCases).map(([k, c]) => [
                    k,
                    each(c as TaskDefExecutionContext[]),
                  ]),
                ),
              }
            : {}),
          ...(entry.defaultCase
            ? {
                defaultCase: each(
                  entry.defaultCase as TaskDefExecutionContext[],
                ),
              }
            : {}),
          ...(entry.loopOver
            ? { loopOver: each(entry.loopOver as TaskDefExecutionContext[]) }
            : {}),
        } as TaskDefExecutionContext;
      });

/**
 * The iterations to select so that a task drawn by `drawnInParents` is on the diagram: for each
 * DO_WHILE around it, outermost first, the iteration its output names the task (or the loop
 * inside it holding the task) in. A task of a loop the server runs, which draws its body in every
 * iteration, is where that loop is. Empty for a task every iteration draws.
 */
export const iterationsHolding = (
  executionTasks: ExecutionTask[] = [],
  task?: ExecutionTask,
): DoWhileSelection[] => {
  const selection: DoWhileSelection[] = [];
  const seen = new Set<string>();
  let child = task;
  // out of the loops the server runs, to the one a loop of code called
  const loopHolding = loopsByBody(executionTasks);
  while (child && !child.parentTaskReferenceName) {
    const loop = loopHolding(refOf(child));
    child = loop
      ? executionTasks.find(
          (t) => t.taskType === TaskType.DO_WHILE && refOf(t) === loop,
        )
      : undefined;
  }
  while (child?.parentTaskReferenceName && !seen.has(child.referenceTaskName)) {
    seen.add(child.referenceTaskName);
    const parent = loopTaskOf(executionTasks, child.parentTaskReferenceName);
    const ref = child.referenceTaskName;
    const pass = [...passesOf(parent).entries()].find(([, ran]) =>
      ran.includes(ref),
    )?.[0];
    if (parent == null || pass === undefined) break;
    selection.unshift({
      doWhileTaskReferenceName: parent.referenceTaskName,
      selectedIteration: pass,
    });
    child = parent;
  }
  return selection;
};

/** `selection` with `update`'s iterations in place of its own for the same loops. */
export const withIterations = (
  selection: DoWhileSelection[] = [],
  update: DoWhileSelection[],
): DoWhileSelection[] => [
  ...selection.filter(
    (s) =>
      !update.some(
        (u) => u.doWhileTaskReferenceName === s.doWhileTaskReferenceName,
      ),
  ),
  ...update,
];

export const executionToWorkflowDef = (
  execution: Execution,
  expandDynamic = [],
  doWhileSelection?: DoWhileSelection[],
  selectedTask?: ExecutionTask,
): [WorkflowDefExecutionContext, StatusMap] => {
  const doWhileModifier =
    doWhileSelection == null
      ? _identity
      : _curry(doWhileSelectionForStatusMap)(doWhileSelection);

  const basicExecutionMap = executionTasksToStatusMap(execution.tasks);

  const updatedExecutionMapWithLatestRetryCount =
    selectedTask && selectedTask?.taskType === TaskType.DO_WHILE
      ? updateStatusMapWithLatestRetryCount(basicExecutionMap, selectedTask)
      : basicExecutionMap;

  const taskExecutionMap = doWhileModifier(
    updatedExecutionMapWithLatestRetryCount,
  );

  return [
    {
      ...execution.workflowDefinition,
      tasks: withTimesRan(
        taskStatusUpdater(
          drawnInParents(
            execution.workflowDefinition.tasks,
            execution.tasks,
            doWhileSelection,
          ),
          taskExecutionMap,
          expandDynamic,
          detachedTasksByParent(execution.tasks, execution.workflowDefinition),
          heldReason(
            execution as { status?: unknown; reasonForIncompletion?: string },
          ),
        ),
        timesRanInLoops(execution.workflowDefinition.tasks, execution.tasks),
      ),
    },
    taskExecutionMap,
  ];
};
