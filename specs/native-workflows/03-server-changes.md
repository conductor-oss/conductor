# 03. Server changes

Each change: what existed on `main` with the code that does it, what changed, the algorithm, edge
cases, configuration, metrics, size. B changes are needed for the flat graph; S changes are
standing items the SDK reaches later. How the work was staged is in [05-plan.md](05-plan.md).

## Where `DeciderService` and `WorkflowExecutorOps` change

| Method | Change | Where below |
|---|---|---|
| `DeciderService.startWorkflow` | a native definition with no tasks schedules nothing, instead of terminating with "No tasks found to be executed"; the bootstrap continuation appends the first entries | B2 |
| `DeciderService.getNextTask`, `WorkflowDef.getNextTask`, `WorkflowTask.next` | none; verified to walk appended entries, including inside fork branches | B2 |
| `DeciderService.checkForWorkflowCompletion` | delegates to `NativeDriver.isComplete`: a native execution is complete when the main lane's last marker is applied and `done` with no `reasonForIncompletion`, every task is terminal and `hasUnappliedLane` is false | B2 |
| `DeciderService.retry` | retries as for any task; lane tasks are `optional`, so exhausted retries do not terminate the workflow, the failed task becomes COMPLETED_WITH_ERRORS as for any optional task, and for native workflows its output records how it failed under `conductor.failedStatus`; a retried attempt is linked to the one before (`retriedTaskId`), whose marker the next decide gives it reset (`retryCount + 1`) | B2 |
| `MetadataMapperService.populateTaskDefinitions` | an overload takes the timeout policy for a task with no registered definition; a native fragment passes `RETRY`, so a worker that dies holding a native task is retried. Standard workflows keep the global default, `TIME_OUT_WF` | B2 |
| `NativeContinuationService.repairAndWake` (every decide) | gives each scheduled task whose entry carries `metadata.continuation` its marker in `nativeState.markers`: new, or for a retried attempt the attempt before's, reset | B1 |
| `WorkflowModel.toWorkflow` | the API shows each marker on its task (`Task.continuation`) and `nativeState` without them | B1 |
| `WorkflowExecutorOps.startWorkflow`, `restart` | `drivers.of(definition).initialize(workflow)`, for a native definition `NativeContinuationService.initialize(workflow)`, sets up `nativeState`; a restart reaches it through `NativeDriver.resetForRestart` | B1, B7 |
| `WorkflowExecutorOps.updateTask` | a continuation's completion (a synthetic id, or a task whose entry names a continuation, `NativeWorkflows.isAwaited`, with `protocol` in the result's output) goes to `completeContinuation` under the execution lock, and the decide it triggers runs in that same acquisition; a stale one is refused with 409 and never applied to the task, as is one for a task a rerun removed. A task update takes no lock and saves the task's whole row; markers are not on it | B2 |
| `WorkflowExecutorOps.decide(WorkflowModel)` | after saving updated tasks, `repairAndWake` pushes the slot holder's message again or offers the execution's slot to the next runnable continuation (`offer`); `NativeDriver.continueCode` saves the workflow row, which holds the markers, then pushes the offers; the decider-queue postpone is capped at `workflowOffsetTimeout` and always written while a continuation is runnable or leased (`NativeWorkflows.needsPromptRevisit`) | B2 |
| `NativeCodeEvaluator` | a new evaluator, `native-code`, reads the case the code took (as `value-param` reads a parameter); every `SWITCH` a native workflow draws carries it, with `switchCaseValue` already fixed to the taken case, and fragment validation refuses any other evaluator on one. `SwitchTaskMapper` and `Switch` are unchanged: the mapper records `outputData.selectedCase` and `evaluationResult` as for any switch | B2 |
| `WorkflowDef` | none but the task-list validation (below); `NativeDefinitionEdits.insertAfter`, `previousTask` and `removeAll` edit an execution's own definition at any depth (`forkTasks`, `decisionCases`, `defaultCase`, `loopOver`) | B2 |
| `ExecutionService.poll` | a synthetic id, or a message naming a task whose entry names a continuation (`isAwaited`) and whose type is not the one polled, goes to `NativeContinuationService.lease` instead of the task path; `lease` hands out what a decide offered, with no lock and no write | B2 |
| `NativeContinuationService.queueName` | always the shared queue of the code type: the task domains of a start do not apply to workflow code | B2 |
| `NativeContinuationService.pin`, `unpin`, `pinnedQueue`, `offerTo` | an execution is pinned to the worker that keeps its code in memory: `nativeState.pinnedTo` and `stamp` from a completion's `pin`; offers go to `<domain>:<codeType>` first while that domain polls, with the shared queue as a fallback after `conductor.app.nativeWorkflow.pinTimeout`; `lease` hands out the stamp and the variables (01 §3, 02 §6, §7) | B2 |
| `WorkflowExecutorOps.rerunWF` | for a native execution, `NativeRerunPlanner.planRerun` decides which tasks go instead of the later `seq` rule, then `NativeRerunPlanner.adjustRerun` (both in `NativeDriver.undoAfter`), whose reopened JOINs are queued only after the rerun task is saved; with no task, `NativeDriver.resetForRerun` (`startOver`, which a restart uses too); a rerun from a native `SWITCH`, `FORK` or `JOIN` task is refused with a 400 | B7 |
| `NativeRerunPlanner.reopenLoopsHolding` | a native rerun from a task inside a loop reopens each `DO_WHILE` holding it at the task's iteration, without the outputs of the iterations that run again | B7 |
| `NativeContinuationService.complete` | stamps each appended entry with `metadata.appendedBy` (`lane#n`), which a rerun uses to undo a continuation's entries | B7 |
| `WorkflowExecutorOps.retry(WorkflowModel)` | `NativeDriver.retry`: rerun from `failedTaskId`, or run the main lane's last continuation again (`NativeRerunPlanner.undoThrow`, `rearmLastMain`) | B7 |
| `WorkflowExecutorOps.skipTaskFromWorkflow`, `pauseWorkflow`, `resumeWorkflow`, `terminateWorkflow`, `cancelNonTerminalTasks` | none | B7 |
| `Join.execute` | live targets for a native JOIN with empty `joinOn`; `lanesSettled` on the markers | B3 |
| `WorkflowSweeper` | skips the "RUNNING with no running task" reset for a native workflow: the running work may be a queued or leased continuation | B2 |
| `WorkflowMessageQueueResource.pushMessage` | none: it pushes the message and runs `WorkflowExecutor.decide(workflowId)`, which offers a native workflow's handler lane (`repairAndWake`) | S2 |
| `MetadataServiceImpl.checkNativeWorkflow`, `WorkflowDef` task-list validation | an empty task list is allowed when `metadata.native` is present (the SDK now registers the graph it discovered from the code, with inline task definitions, so the list is normally not empty); native definitions refused when `conductor.app.nativeWorkflow.enabled=false` | B1 |
| `NativeContinuationService.initialize` | clears the execution's own copy of the definition's `tasks` when the registered definition carries discovered entries, so the execution starts empty and holds only what the code calls | B1 |

## B1. Engine state: `TaskContinuation`, `NativeState`, the skeleton

### Before

Task types are the `TaskType` enum; a definition task becomes task models through the mapper for
its type, and `TaskMapperContext.createTaskModel` copies the entry (`WorkflowTask`, with its
`metadata`) onto the model. A definition needs at least one task. Nothing on a task or a workflow
describes code waiting on it.

### Change

1. `TaskContinuation` in `common/.../metadata/tasks/`, and a `continuation` field on `Task`, which
   the API fills from the workflow's markers. `TaskModel` has none: a task's row is saved
   without the workflow lock (a worker's result, an async system task's run), from a copy that may
   be older than the marker. Fields, proto ids 1 to 7 in this order: `leased`,
   `retryCount`, `endTime`, `done`, `recorded`, `resumedWith`, and `n`, set only on the handler
   lane's marker (its run number) (02 §5). Empty values are not stored, so a marker that has not
   run is `{}`. Which continuation a task's marker is comes from the task's entry
   (`metadata.lane`, `metadata.continuation`), and where it stands is derived: applied is
   `endTime > 0`, leased is `leased`, runnable is a terminal, evaluated task with neither.
   `reset()` returns a fresh marker with `retryCount + 1` (and the same `n`), for a retried or
   rerun task: another attempt, so a completion of an offer made before the reset never matches.
   A restart and a rerun from the start rebuild the bootstrap and handler markers the same way,
   since their ids stay the same.
2. `NativeState` in `common/.../run/`, and a `nativeState` field on `Workflow` and `WorkflowModel`.
   Fields: `bootstrap` and `handlers` (both `TaskContinuation`), and `replies` (every handled
   message by the sender's id), `markers`: every task marker, by task id, and `pinnedTo` and
   `stamp`, the worker that keeps the code in memory (not proto fields). Null for other
   workflows. The bootstrap is always `main` #1 and
   the handler marker's lane always `handlers`, so neither is on a marker; the handler marker's `n`
   counts its runs. Stored, the bootstrap is `{}` until it applies and the handler lane
   `{"n": 4}`. The code type and the continuation timeout are
   read from the execution's definition (`metadata.native`), never copied here.
3. Every decide (`repairAndWake`): a scheduled task whose entry's `metadata.continuation` is a
   number and has a `metadata.lane` gets a new marker in `nativeState.markers`
   (`NativeWorkflows.markerOf`); a retried attempt gets the attempt before's, reset.
4. `NativeContinuationService.initialize(workflow)` (through `NativeDriver.initialize`, which
   `startWorkflow` calls via `drivers.of(workflowDefinition)` when
   `NativeWorkflows.isNative(workflowDefinition)`, and through `NativeDriver.startOver` on a
   restart or a rerun with no task): first, if the
   execution's copy of the definition has tasks (the graph the SDK discovered from the code at
   registration, 02 §2), replace them with an empty list, so the execution starts empty and its
   copy holds only what the code calls; then a new `bootstrap` (runnable until it applies), and
   `handlers` = `TaskContinuation.handlerRun(1)` when `metadata.native.handlers` is true.
   On a restart both are the previous markers `reset()`: the same `n`, `retryCount + 1`. The code
   type is always `<name>.v<version>.code` (`codeType`), and the continuation timeout is read from
   `metadata.native.continuationTimeoutSeconds` (default 30) when a continuation is handed out.
5. `WorkflowDef`: the "at least one task" rule is relaxed when `metadata` has `native`.
   `MetadataServiceImpl.checkNativeWorkflow` refuses a native definition when
   `conductor.app.nativeWorkflow.enabled` is false, and logs when it declares handlers while
   `conductor.workflow-message-queue.enabled` is false. A discovered task list is validated like
   any definition's: its `SIMPLE` entries carry inline task definitions for that reason.
6. `TaskType` has no `CODE` or `RECORD`; no engine-only task types exist.

Size: 1 day.

## B2. Driving the code: wake, lease, complete

### Before

`DeciderService.decide` walks pending tasks; when a task is terminal and not yet executed it marks
it executed and asks `getNextTask(workflow, task)`, which calls `WorkflowDef.getNextTask` and, for
container tasks, `WorkflowTask.next`, reading the live lists. `ExecutionService.poll` pops ids from
`QueueUtils.getQueueName(taskType, domain)`, drops ids of terminal tasks, sets the task
`IN_PROGRESS` and hands it out. `WorkflowExecutorOps.updateTask` applies a `TaskResult` to a task
and decides.

### Change: wake-up

1. `DeciderService.decide` evaluates the terminal task the code paused on (`executed` true) as
   for any task; it does not touch the marker.
2. `WorkflowExecutorOps.decide(WorkflowModel)`, after `updateTasks`, for native workflows:
   `NativeDriver.continueCode` calls `repairAndWake(workflow)`, which returns whether the workflow
   row changed and the offers to push (`Wakeups`). Nothing has to become runnable: a continuation is runnable as soon as
   its task is terminal and evaluated, which the decider's evaluation already saved, and the
   handler lane as soon as messages are queued. The workflow row, which holds every marker, is saved if
   dirty, then `push` sends each offer with `queueDAO.pushIfNotExists` to its queue (below).
   Saved before pushed, pushed idempotently, so a leased marker in storage always has a message
   or a repair coming, and a marker has at most one outstanding message however many decides run.
3. `queueName(workflow)`: the code type, the shared queue every host of the code polls. Task
   domains do not apply: a `taskToDomain` entry for the code type or `*` routes the run's tasks,
   not its continuations. `offerTo(workflow, messageId, delay)` decides where an offer's message
   goes: the shared queue, or, for an execution pinned to a domain that polled lately, the pinned
   queue with the shared queue as a delayed fallback, which `push` sends too.
4. `WorkflowSweeper`: the "RUNNING with no running task, reset the last task" repair is skipped
   for a native definition (`NativeDriver.isStalled` is false); the sweeper's `decide` runs
   `repairAndWake` instead.
5. `WorkflowExecutorOps.decide`, where it postpones the workflow's decider-queue entry:
   `ExecutorUtils.computePostpone` derives the postpone from the in-progress tasks (remaining
   response timeout, wait deadline, poll timeout), capped at `maxPostponeDurationSeconds`
   (3600 s). While `NativeWorkflows.needsPromptRevisit(workflow)` is true (a task
   marker not yet applied that is leased or whose task is terminal, a bootstrap not yet applied,
   a leased handler marker, or a `SCHEDULED` task whose queue message may have been lost to a storage failure), the revisit is set to at most `workflowOffsetTimeout` (30 s) with `setUnackTimeoutIfShorter`, which replaces a longer postpone but never extends one, so that a busy workflow's constant decides cannot keep the sweeper away,
   so the next decide, and `repairAndWake` with it, comes soon enough to re-push a lost wake-up or
   to re-offer a lease whose holder died. Found by the chaos run under the earlier per-worker
   routing: a worker was killed right after its continuation was queued to its own queue, the
   sweeper's decide had postponed the workflow by an hour, and the message sat there until then.

### Change: offer (in a decide) and hand-out (the poll)

A continuation is given out under the execution lock: by a decide, or by `completeContinuation`
re-offering one it deferred, which then runs its decide in the same acquisition.
`NativeContinuationService.repairAndWake`, on every decide:

1. The slot holder, the one leased marker (on a task, the bootstrap or the handler lane): its
   offer is pushed again (`pushIfNotExists`, which repairs a lost message), and nothing else is
   offered.
2. With no marker leased: the handler lane when `workflowMessageQueueDAO.size(workflowId) > 0`
   (messages are handled before the code continues; this is how a pushed message wakes the
   handler lane); otherwise the bootstrap while it is not applied; otherwise the runnable task
   marker (latest attempts: not applied or leased, its task terminal and `executed`) whose task
   ended first, by the task's `endTime`. A deferred continuation keeps its turn, because the
   decide that applies its completion offers it again at once (below), so it holds the slot
   through its backoff.

`offer(workflow, marker, messageId, delaySeconds)`: marker `leased` (the slot until it applies), at
its current `retryCount`, which an offer does not change. The decide saves the workflow row,
which holds the marker, then pushes
each `Offer(messageId, queue, delaySeconds)` to the code type's queue with `pushIfNotExists`.

`ExecutionService.poll`, in the loop over popped ids, before the terminal-task check: if the id is
synthetic (`contains("|")`), or names a task whose entry names a continuation (`isAwaited`) and
whose type is not the type being polled (the task the code paused on), `lease(queueName, id, task, workerId)` with the task it read,
and add the returned task if any; `continue`. `lease` takes no lock and writes nothing:

1. Resolve the workflow id: from the synthetic id, or from the task.
2. Load the workflow. No `nativeState`, or terminal: remove the message, return null.
3. Find the marker: the task's entry in `nativeState.markers`, or `nativeState.bootstrap` /
   `nativeState.handlers`. Unless it is leased and the queue is the code type's shared queue or
   the execution's pinned queue, the message is stale (an old wake-up):
   remove it, return null.
4. `setUnackTimeout(queue, id, continuationTimeout)` (milliseconds). Taken from the pinned queue,
   the shared queue's copy gets at most `pinTimeout`; taken from the shared queue, the pinned
   queue's copy is removed.
5. Return the task's `Task`, or for a synthetic id `syntheticTask(...)`: `taskType` and
   `taskDefName` the code type, `referenceTaskName` the lane, `workflowInstanceId`,
   `workflowType`, `correlationId`, `workflowPriority`, `status IN_PROGRESS`, `scheduledTime`
   and `startTime` now, `workerId` the poller, the marker, a `workflowTask` entry whose
   `metadata` names the continuation (`lane` `main` and `continuation` 1, or `lane` `handlers` and
   `continuation` the handler marker's `n`), which is where the SDK reads lane and number for
   every continuation, and for `handlers` `inputData.messages`, up to 10 claimed with
   `workflowMessageQueueDAO.claim(workflowId, 10, "handlers", n)`.

The awaited task's status, worker id, poll count and start time are not touched. Concurrency and
rate limits, which apply to the awaited task's definition, are not consulted for a continuation. A
worker that dies leaves the message to the queue's redelivery after the continuation timeout; the
next worker runs the same offer (same `retryCount`), and the first completion applies while the
other is refused because the marker is no longer leased at that `retryCount`.

### Change: complete (the update)

`WorkflowExecutorOps.updateTask`: a synthetic id goes to `completeContinuation(result, null)`, and
a task whose entry names a continuation (`isAwaited`) and whose result's `outputData` has `protocol` to `completeContinuation(result,
task)`, both through `completeContinuationLocked`: the completion changes the workflow row, which
only a decide writes, so it takes the execution lock (busy: `TransientException`, the worker
retries), applies the completion, decides, and releases the lock, so the completion and its decide
share one acquisition. A `ConflictException` (a stale completion, such as one that arrives after a
rerun reset the marker) is rethrown after the decide; it never reaches the task. Everything else is
an ordinary task update, so a worker's report of the awaited task itself never collides with the
continuation's completion. A task update takes no lock and saves the task's whole row; the
code's progress is not on that row (the markers are on the workflow row, `NativeState.markers`),
so a late task save cannot undo a continuation that applied.

`completeContinuation` loads the workflow with its tasks, ignores the completion if the workflow is
terminal, calls `NativeContinuationService.complete(workflow, awaited, result)`, then: saves the
workflow row, then the touched tasks (the `workflow-saved-last` mutant reverses the order for
the bench); acknowledges the queue message (`queueDAO.remove(ackQueue, ackId)`); on `Completion.deferred`
offers the same continuation again, saved with the rest and pushed with the backoff as the delay,
unless `Completion.waitsForHandlers` (in memory, never stored) is set (pushed after the acknowledgement, which would otherwise
delete it: the offer reuses the message id); on `finished` (the code raised, or its fragment was
rejected) calls `terminate(workflow, new TerminateWorkflowException(reason, FAILED, causeTask))`.
A code that returned is completed by the decider (`checkForWorkflowCompletion`, `NativeDriver.isComplete`). It returns a
stand-in `TaskModel` of the code type, `COMPLETED`. Through `update-v2`, `TaskResource.updateTaskV2`
then polls the continuation queue for this worker's next continuation, without waiting: it returns
one only if one is already there.

`NativeContinuationService.complete`, in memory, under the lock the caller holds:

1. **Validate the lease.** The marker must be leased at the output's `retryCount`, and the
   output's `n` must be the continuation's number: its entry's `metadata.continuation` for a task,
   1 for the bootstrap, the handler marker's `n` for the handler lane (the `no-retry-count-fence`
   mutant skips the `retryCount` check). Otherwise `native_stale_completion`
   and `ConflictException` (HTTP 409).
2. **Status.** `FAILED_WITH_TERMINAL_ERROR` (replay divergence) defers with "diverged: <reason>";
   the workflow keeps running. Any other non-`COMPLETED` status defers with
   "worker reported <status>". Both are offered again after 2^`retryCount` seconds, counted before
   the deferral adds one (1, 2, 4, ...), at most 60. Every deferral (`defer`) clears `leased`,
   adds one to `retryCount`, sets the workflow's `reasonForIncompletion` to the reason (one
   continuation runs at a time, so the reason is the run's; the next one that applies clears it),
   and counts `native_completion_deferred`.
3. **Protocol.** `protocol` must be the number 2 (`RejectedFragmentException`, reason `protocol`).
4. **Variables.** The variables the completion wrote are applied as written. One continuation
   runs at a time (the slot), and a second run of the same offer is refused by the lease check,
   so nothing else changed them while it ran.
5. **Completion guard.** `done` without `error` on the main lane: `pendingMessages` defers while
   the handler marker is leased, or `workflowMessageQueueDAO.size(workflowId) > 0`.
   The reason is prefixed `waiting for handlers: ` and `Completion.waitsForHandlers` is set, so the
   marker is not re-queued: competing for the slot, it could win every time and the signal would
   never run. `repairAndWake` offers the handler lane before any other continuation while messages
   are queued, and this one once the slot is free and none are. Nothing reads the reason text
   back. the `no-completion-deferral` mutant disables it.
6. **Fragment.** Everything is checked before anything is written, so a rejected completion
   changes neither the definition nor the variables. `readFragment` (must deserialize to
   `List<WorkflowTask>`), split into runs by `metadata.after` (`runs`), `validateFragment` (02 §8:
   the size counts nested entries, and each run's anchor must be in the definition or drawn by an
   earlier run of the same fragment; one it does not find is a `RejectedFragmentException` with
   reason `fragment`), and the variables' size against
   `maxWorkflowVariablesPayloadSizeThreshold`. Then `populateTaskDefinitions` and each run goes in:
   at the end of the list for the bootstrap, else `insertAfter(definition, anchor, entries)`. The
   anchor is the run's first entry's `metadata.after` when set (code that left a `switchOn` case
   appends after the switch, not inside the case where it paused), else the awaited task's
   reference; `insertAfter` finds it at any depth (`forkTasks`, `decisionCases`, `defaultCase`,
   `loopOver`). Preview entries inside a `SWITCH`'s untaken cases are validated and counted like
   every other nested entry; nothing marks them special on the server.
7. **Apply the rest.** The completion's `variables` are merged into the workflow's variables,
   `replies` replaces `nativeState.replies`, and
   `release` ends each `releases[].ref` task that is not terminal with `endTime` and the given
   `output`: `COMPLETED` and `executed false`, or, when the entry's `status` is `SKIPPED` and the
   task is a `HUMAN` or `WAIT`, `SKIPPED` and `executed true`, since the decider passes over
   `SKIPPED` tasks and the continuation awaiting the task runs only once it is executed. Any other
   `status` completes the task and logs a warning.
8. **Record.** `endTime` (`endTimeNow`: now, but after the latest `endTime` of every marker, the
   bootstrap's included, replay's order), which makes the marker applied; `leased` false; `recorded`, `resumedWith`, `done`; the workflow's
   `reasonForIncompletion` null (what held the code back no longer does); a main lane that
   returned sets the run's output to its `result`. For the handler lane,
   `nativeState.handlers` becomes `TaskContinuation.handlerRun(n + 1)`; for any other lane, `pin`
   sets `nativeState.pinnedTo` and `stamp` from the output's `pin`, or clears them.
9. **Re-evaluate.** The awaited task gets `executed = false` and is returned among the touched
   tasks; the next decide finds the appended entries after it. For the bootstrap, the start path
   schedules the first top-level entry.
10. **Finish.** `done` with `error` on the main lane: `finished`, `FAILED` with `error.message` as
    the reason and the task named by `error.ref` as the cause. The reason is set on the workflow
    with the marker, so a run saved before it is ended reads as failed: the decider completes a
    native run only when its main lane is done and it has no `reasonForIncompletion`. `done` without `error` finishes
    nothing here: the run's output is already the `result`, and the decider completes the workflow
    once everything the fragment appended has run.

A `RejectedFragmentException` at any step records the marker applied (`endTime`) with `done`,
sets the workflow's `reasonForIncompletion` to its message, counts `native_fragment_rejected` with the reason, and finishes the workflow
`FAILED` with the message.

### Edge cases

- `checkForWorkflowCompletion` for a native workflow requires the main lane's last marker to be
  applied, `done` and without an error, every task to be terminal, and no task's latest attempt to
  have a marker not yet applied (`hasUnappliedLane`), so a lane nothing joined finishes first. Code that returned without
  calling anything has no tasks to wait for and is complete; a definition with every task terminal
  while a marker is runnable or leased is not.
- `isLazyEvaluateWorkflow` needs no exemption: a task inside a fork whose JOIN has `joinOn: []`
  is not listed by any join, so its completion decides at once.
- A crash between saving the workflow row and the task row leaves a leased marker whose fragment
  is already in the definition. The lease expires, the continuation runs again, and the SDK finds
  its entries already in the definition (a call whose reference name exists pauses on it or reads
  its result). `<!-- TODO: verify against live server -->`
- Two continuations of one execution: a decide offers one only while none is leased;
  `complete` frees the slot on every outcome and the decide that follows offers the next.
- Two workers with the same continuation: the queue hands a message to one poller at a time and
  redelivers it after the continuation timeout. Both run the same offer; the first completion
  applies, the second finds the marker applied (or deferred and offered again at
  `retryCount + 1`) and is refused with 409. A completion from an earlier offer fails the
  `retryCount` check.
- The poll takes no lock and writes nothing. A completion takes the execution lock, is applied,
  and runs its decide in the same acquisition. A pushed message is stored without the lock, then
  a decide runs and offers the handler lane.
- The definition in the workflow row grows by one entry per call; every append rewrites the row.
  `maxDefinitionTasks` fails cleanly with a reason that names the limit. Raising the limit is the
  large-loops round. Each awaited task adds a small marker to `nativeState.markers` on the
  workflow row.
- Lock lease: `complete` runs inside a decide, under the execution lock (`lockLeaseTime`, 60
  seconds). Validation
  of a 500-task fragment is milliseconds.
- Fragments are bounded by `maxFragmentBytes` and `maxDefinitionTasks`, variables by
  `maxWorkflowVariablesPayloadSizeThreshold`; the completion's output is not saved on a task, so
  `maxTaskOutputPayloadSizeThreshold` does not apply to it.

### Configuration

`ConductorProperties.NativeWorkflow`, prefix `conductor.app.nativeWorkflow`:

| Property | Default | Meaning |
|---|---|---|
| `enabled` | true | refuse native definitions when false |
| `maxFragmentBytes` | 1 MB | serialized fragment |
| `maxDefinitionTasks` | 5000 | nested count of the execution's definition after append |
| `definitionTasksWarnPercent` | 80 | share of `maxDefinitionTasks` at which a growing definition is logged at WARN and counted, at least one task; 0 or less turns it off, above 100 it never fires |
| `pinTimeout` | 5 s | how long the worker an execution is pinned to has to take, then complete, an offer before any worker may |

### Metrics

Every metric below is tagged with `workflowName`. Prometheus names add the `_total` suffix to
counters.

| Metric | Type | Tags | Meaning |
|---|---|---|---|
| `native_definition_near_limit` | counter | | an appended fragment took the definition to `definitionTasksWarnPercent` of `maxDefinitionTasks` |
| `native_completion_deferred` | counter | `reason` | a continuation will run again: `diverged`, `worker_failed`, `waiting_for_handlers` |
| `native_fragment_rejected` | counter | `reason` | a fragment was refused, or the code diverged (`diverged`) |
| `native_stale_completion` | counter | | a completion arrived for a lease that had ended |

Alerting on held executions, in PromQL:

- Something is held right now: `sum(rate(native_completion_deferred_total{reason="diverged"}[5m])) > 0`.
  A held execution retries at least once a minute while a worker polls its code type, so this
  stays above zero until the hold ends and needs no cluster-wide state.

There is no gauge of the number of held executions. Each server only sees the holds it processes,
and counting them across the cluster would mean scanning running executions. With no worker
polling the code type, a held execution stops retrying and these signals go quiet; then
`task_queue_depth{taskType="<name>.v<version>.code"}` stays above zero where the code type has a
task definition; it counts the shared queue, not domain queues. The UI shows since when the held
continuation could run ("Waiting since", its task's `endTime`) and how many times it was retried
("Retries so far", its marker's `retryCount`).

Size: 5 days including unit tests; integration specs are in B3's and 04's estimates.

## B3. `JOIN` with live targets

### Before

`JoinTaskMapper` copies `workflowTask.getJoinOn()` into the join task's input at scheduling.
`ForkJoinTaskMapper.getMappedTasks` schedules the `JOIN` together with the fork and requires the
next definition task to be a `JOIN`. `Join.execute` reads `joinOn` from the input, treats the join
as complete when every listed task is terminal, and applies `optional` and `permissive` per listed
task. `Join` is asynchronous, re-evaluated by the system task worker.

### Change

In `Join.execute`, when the input's `joinOn` is empty, the join is not a loop-over task and the
workflow is native: `liveJoinTargets` computes the references of the last entry of each
`forkTasks` list of the preceding fork in the current definition; when that entry is a finished
`SWITCH`, the last entry of the case it took instead, at any depth. If the fork is not in the
definition the JOIN is reading (a copy loaded before the decide that appended it was saved),
return false and wait for the next evaluation. Return false while
`NativeWorkflows.lanesSettled(workflow, joinOn)` is false: every target must be
terminal and carry no marker or an applied marker with `done`. the `join-ignores-lanes` mutant
skips the check. Then proceed unchanged.

Two more forms exist for lanes the code does not wait for at once. A JOIN with
`metadata.detached: true` completes immediately. A JOIN with `metadata.waitFor` targets the named
lanes instead of the preceding fork, and can sit anywhere after it; it waits for the next
evaluation when a lane is not in the definition it is reading. All targets include the branch ends
of any fork a branch started. Native JOINs do not use `joinMode: SYNC`: a JOIN re-evaluated without
pause takes the workflow lock continuously and refuses task updates. They back off as a standard
JOIN does, up to the system task callback duration. After each decide of the execution, the server
puts each JOIN that can end now on its queue with no delay, so a JOIN ends right after its last
lane and not one backoff later. A JOIN evaluation that is in progress when the last lane ends can
set the backoff again; the JOIN then ends at its next evaluation, one backoff later at most.

### Edge cases

- A branch whose last task carries a marker not yet applied: the lane has more to say; not
  settled.
- A branch whose last task carries an applied marker without `done`: the branch's real last
  entry was appended after it and this copy of the definition does not show it yet; not settled.
  `done` is kept on the marker for this: the JOIN reads the definition and the tasks in two reads
  without the workflow lock, so whether the lane ended cannot be taken from the definition it
  read; `done` is read with the task.
- A lane task that fails: it is optional; its continuation runs and ends the lane with `done` and
  `error`, so the branch settles and the join completes; the lane that calls `get()` throws.
- Dynamic forks keep fixed targets (`ForkJoinDynamicTaskMapper` sets `joinOn`).
- `joinOn: []` after a `FORK_JOIN` in a non-native definition keeps its old meaning (completes at
  once); the live-target rule is gated on `metadata.native`.
- Loop-over joins keep the iteration-suffix mapping.

Size: 2 days.

## B4. Recorded values

`once`, `now` and `random` are not tasks. The continuation that computes them reports them in the
completion's `recorded` map, and `complete` stores the map on the marker (`recorded` on the task's
marker in `nativeState.markers`, or on `nativeState.bootstrap`). A replay reads them from the applied markers. No
server task type, mapper or system task is involved. Output size is covered by the task row and
the payload thresholds.

Size: none beyond B2.

## B5. UI: continuation on the task panel, engine state on the summary

### Before

`ui-next` builds the execution graph from `execution.workflowDefinition` and renders every task.
The task panel (`ui-next/src/pages/execution/TaskSummary.tsx`) shows the task's fields; the
execution summary (`ExecutionSummary.tsx`) shows the workflow's.

### Change

1. Drawn from what ran, with the standard diagram (`withNativeGraph` in
   `ui-next/src/pages/execution/state/nativeGraph.ts`). When `workflowDefinition.metadata.native`
   is set, the page draws the execution's own definition, the run list (01 §1): the tasks in the
   order the code called them. A plain Java `if`, `switch` or loop has no entry, so it draws
   nothing. A loop of the code (02 §9: `doWhile`, a `forEach` whose body is code) has no task on
   the server. When the execution is fetched, the page reads each one from the entries tagged with
   it (`metadata.loops`, `metadata.passes`):
   - A run of the loop is a stretch of entries tagged with it. A new run starts where the pass of
     a loop around it changes, or where its own pass goes back down. So a loop nested in another
     has one run per pass of the outer loop. The first run of a loop is named after it, and the
     next ones `name_2`, `name_3`, …, as repeated calls are. The entries do not say where a run
     starts, so two runs in a row of one loop, with no entry between them, are drawn as one when
     the second does not start at a lower pass than the first ended at (each made one pass, say).
   - A run has ended when its own lane went on: an entry outside it follows in the lane's list,
     the lane is done (`continuation.done` on a task of it), or the execution completed. Another
     lane going on says nothing, nor does a fork's `JOIN`, whose entry is there while the lanes
     run. A run is as the tasks in it when one failed or is in progress (in its own lane, also as
     those of a loop the server runs); else it is completed when it ended, in progress while the
     execution runs, and canceled when the execution stopped first. A run that ended is also
     canceled when an `async` lane of it was.
   - A failure that the code caught can also stop a run that ended. The page looks for one in the
     run's last pass:
     - The run is `FAILED` when the code threw the failure again, called nothing else, and the
       workflow failed. The SDK then adds a `TERMINATE` right after the run, whose
       `terminationReason` names the task (`task <ref> <status>: …`).
     - The run is `COMPLETED_WITH_ERRORS` when the failure is of its last task, or when a `forEach`
       has items left: most often, the code caught the failure around the loop.
     - Otherwise the run is completed: its body handled the failure and went on.
     - A caught failure did not stop a `doWhile` whose condition was `false`. The SDK records the
       condition after each pass (`<loop>_again`, `<loop>_again_2`, … in `continuation.recorded`).

     ```java
     forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
         try {
             tasks.charge(n);        // fails for order 3
         } catch (TaskFailure e) {
             tasks.refund(n);
             throw e;                // orders is FAILED, with 3 iterations
         }
     });
     ```

     These are not failures that stop a run:
     - the failure of an `EVENT` or a `START_WORKFLOW`: the code does not wait for them;
     - a `HUMAN` task nobody answered in time, and the `JOIN` that waited for it: the code gets an
       empty answer;
     - a check of a `repeatUntil` that a later check followed: the code gets the last one only;
     - the failure of an `async` lane that the body did not join, when the code caught it;
     - with items left, a failure in a nested loop that made another pass after it.
   - The entries do not always say how a run ended, so some runs are drawn wrong. With 5 items:

     | The code | It ran | The page shows |
     |---|---|---|
     | The body handles the failure of its last task: `try { boom(5); } catch (TaskFailure e) { }` | `COMPLETED`, 5 | `COMPLETED_WITH_ERRORS`, 5 |
     | The body handles the failure of item 3, and items 4 and 5 call nothing | `COMPLETED`, 5 | `COMPLETED_WITH_ERRORS`, 3 |
     | Item 5 fails, the body undoes it and throws it again, and the code catches it around the loop | `COMPLETED_WITH_ERRORS`, 5 | `COMPLETED`, 5 |
     | Item 3 throws an `IllegalStateException`, and the code catches it around the loop | `COMPLETED_WITH_ERRORS`, 3 | `COMPLETED`, 5 |
     | Item 2 joins an `async` lane that had already failed, and the code catches it around the loop | `COMPLETED_WITH_ERRORS`, 2 | `COMPLETED`, 5 |
     | Item 2 joins an `async` lane that started before the loop and fails, and nothing catches it | `FAILED`, 2 | `COMPLETED`, 5 when the lane had already failed, else `COMPLETED_WITH_ERRORS`, 2 |
     | Item 2 starts an `async` lane that fails, the code joins it after the loop, and nothing catches it | `COMPLETED`, 5 | `FAILED`, 5 |
     | Item 2 joins an `async` lane whose `forEach` of one task fails, and nothing catches it | `FAILED`, 2 | `COMPLETED`, 5 |
     | The body handles the failure of item 5, and the code throws it after the loop | `COMPLETED`, 5 | `FAILED`, 5 |
     | In item 5, the body joins an `async` lane that handles the failure of its own last task, or started a lane that fails and did not join it | `COMPLETED`, 5 | `COMPLETED_WITH_ERRORS`, 5 |
     | Item 3 stops the loop, and a `finally` around the loop calls a task | `FAILED`, 3 | `COMPLETED_WITH_ERRORS`, 3 |
     | A `doWhile` ends on the failure of attempt 3, and the code throws it and calls nothing before | `COMPLETED`, 3 | the task's failed status, 3 |

     `nativeGraph.recorded.test.ts` has real executions of these. `nativeGraph.generated.test.ts`
     draws 50,000 generated workflows, and allows only the cases in the table and in this list.
     These are less common, and the page has no sign to tell them apart:
     - A run that stopped is also drawn as completed when:
       - an exception that is not a task's failure ended an `async` lane, or its `TERMINATE` has no
         `metadata.loops`;
       - a `doWhile`, or a pass whose nested loop went on, handled the failure and threw it to a
         `catch` around the loop;
       - its last task is a loop the server runs that failed, no items were left, and the code
         caught the failure around the loop;
       - its body joined an `async` lane that went on after its failure, and the code caught it
         around the loop;
       - the failure is of a task from before its last pass: the code kept it and threw it later,
         or the lane started earlier;
       - it is a `doWhile` in a plain Java loop, and its next run called nothing: the SDK records
         the end of that run on the last task of this one.
     - A run that failed the workflow is drawn as `COMPLETED_WITH_ERRORS` when the exception wraps
       a task's failure and its `TERMINATE` has no `metadata.loops`.
     - A run that handled a failure, or whose failure the code caught around the loop, is drawn as
       `FAILED` when the code then threw that failure out of the workflow, and the entries show no
       call in between. A `join` of a lane that called nothing is such a call.
     - A run that ended is drawn as in progress, or as canceled, while its lane made no task after it
       and the entries do not show that the lane is done.
     - The SDK puts `async` lanes started with no call in between in one fork, which has the pass of
       the first. When they are of several passes, the run can have the end of another pass, or be
       drawn as two runs, or as one with the next. The entries show this only when one run has
       tasks of several passes of a loop around it.
     - A completed `forEach` whose own lane made no task has the passes seen: only the tasks of that
       lane have `metadata.loopItems`. A fork made after the loop has none, or that of the next run.
     - A run is drawn twice when its entries are not together:
       - the code caught an exception that is not a task's failure, called a task, and threw it
         again: its `TERMINATE` has the loop it was first thrown in;
       - in a `switchOn` case, the run started an `async` lane or threw such an exception, and that
         ended the case: the fork or the `TERMINATE` comes after the `SWITCH`.
   - The recorded data shows how these runs ended, but the page does not use it yet:
     - A run whose body only starts `async` lanes has too few passes: the page reads the pass of the
       fork, and not of the tasks in it.
     - A `doWhile` that an exception stopped is drawn as completed. A pass that throws records no
       condition, so the last task that the lane waited for has no `<loop>_again`.
     - Two runs in a row of a `forEach` with other numbers of items are drawn as one, with the
       higher number.
     - A run that failed the workflow while an `async` lane of it ran is drawn as `CANCELED` when no
       task in it has a failed status: its body made a call after the failure, then threw it again,
       or its `TERMINATE` has no `metadata.loops`.
     - A run with a failure that the code threw out of the workflow, after another call, is drawn as
       `FAILED`: an `async` lane caught it around the loop, called a task and threw it again, or the
       code joined the lane that failed after the loop (as in the table, when that `JOIN` is
       recorded). The call is in the list of the run's lane, after the run.
     - A run that ended is drawn as in progress, or as canceled, when its lane is done and so are its
       tasks, but its body only made calls that the code does not wait for. The mark of the lane's
       end is on a task before the run.
   - Each run becomes a `DO_WHILE` entry with that reference, whose `loopOver` holds the entries
     the run made. It also gets a `DO_WHILE` task whose iterations are its passes. A
     completed `forEach` has as many as `metadata.loopItems` gives, so a pass that called nothing
     is one, with an empty output; one that failed, was stopped or still runs has the passes it
     reached. Its
     `iteration` is that count, a nested run's too, and its output for each pass (`outputData[n]`)
     names, by reference, what ran in it. The task of a nested run is a task of the outer run,
     named in the outer run's output for the pass it ran in.
   - Each task made in a run, and each entry nested in one (such as a fork's lane), gets that run
     as its `parentTaskReferenceName` and the pass it ran in as its `iteration`. A loop the
     server runs (a `forEach` of one task call, a `repeatUntil`) keeps its own `iteration`: the
     iterations it made, not the pass it ran in.
   - A call of the code runs once, under a reference of its own, so the panel lists its runs as
     attempts. Only a task in the body of a loop the server runs is listed by iteration, of the
     loop whose definition holds it (`loopsByBody` in `executionMapper.ts`), native or JSON.

   The page sets these on the fetched tasks only. The server does not set
   `parentTaskReferenceName` on a native task: the chat-completion mappers
   (`ChatCompleteTaskMapper`, `AgentChatCompleteTaskMapper`) read the tasks sharing an LLM task's
   parent as its conversation history, so a parent set by the server would add every earlier
   task of the loop to the prompt of an `llm(...)` call made in it. From there no rendering
   decision asks whether the workflow is native: the diagram, statuses and iterations are those
   of any workflow. `metadata.native.graph` is not read.

   A `DO_WHILE` whose `loopOver` entries are tasks that name it as their `parentTaskReferenceName`
   draws, in the iteration selected (the last that ran something by default), only the entries its task's output
   for that iteration names (`drawnInParents` in `executionMapper.ts`). So an iteration shows what
   that pass called and nothing it skipped, nested loops included. A task opened by the page's
   link (`taskId`, `taskReferenceName`) or selected outside the diagram (the task list, the
   timeline) selects, in each such `DO_WHILE` around it, the iteration that draws it
   (`iterationsHolding`), so the diagram shows it; a task in the body of a loop the server runs
   selects those that draw that loop. In the panel's list, the last iteration has the loop's own
   status, so the one a loop failed on is shown failed. The rule is not native-specific: a JSON loop's
   tasks name no parent, and draw every iteration's body as before.

   The count in a node's corner is iterations. A `DO_WHILE`'s is the iterations it ran, any
   loop's. A call in such a loop counts the iterations of the loop it ran in: those whose output
   names an entry made by the same call of the code (the same `metadata.site`), however many times
   it was made in one, as a definition's task in a loop counts the iterations it ran in
   (`timesRanInLoops` in `executionMapper.ts`). A call that has no task (the call a case not taken
   would have made) ran in none, and has no count.
2. `TaskSummary.tsx`: when `taskResult.continuation` is set, a "Continuation" row with
   `lane #n — state` (`continuationOf` in `held.ts`: lane and number from the task's
   `workflowTask.metadata`, the state derived as in 02 §5: waiting, runnable, leased or applied),
   and a "Continuation applied" row from the marker's `endTime`. `metadata.site` on the entry gives the source line.
3. `ExecutionSummary.tsx`: when `execution.nativeState` is set, a row with the code type and
   the number of applied continuations; the bootstrap state while it is not
   applied; and the handler lane's run number, running while its marker is leased and idle
   otherwise. A held run's `reasonForIncompletion` is not shown as a reason row or an alert: the
   "Waiting for compatible code" row explains it.
4. A `SWITCH` emitted by `switchOn` needs nothing new: the existing switch mapper
   (`ui-next/src/components/features/flow/nodes/mapper/switch.ts`) draws one branch per key of
   `decisionCases`, an empty list as an empty branch, `defaultCase` last, and marks the branch
   equal to `outputData.selectedCase` as the one taken (the default branch when `selectedCase`
   names no declared case). The preview entries the SDK puts in untaken cases
   (`metadata.preview: true`, names `<base>_if_<key>`) are definition entries with no task row, so
   they render as the untaken branch of a JSON switch does: the nodes the branch would have run,
   without a status. Neither the server nor `ui-next` reads `metadata.preview`. The decision with
   all its cases, and what each would have done, is visible as it is for a JSON switch.
5. A held execution draws a pseudo step, type `HELD_STEP`, after the task the code paused on
   (`executionMapper.ts`, `HeldStep.jsx`): a dashed box reading "Waiting for compatible code".
   Clicking it opens `HeldStepPanel.tsx` in the right panel, which shows what the execution did
   against what the code calls now, why it is waiting, what that means, the current state and what
   to do. An execution is held when it is running and the workflow's `reasonForIncompletion`
   starts with `diverged: ` (`heldReason` in `held.ts`); the held step is the task whose marker is
   leased (`heldAt`). The current state shows "Waiting since" from when that task ended and
   "Retries so far" from its marker's `retryCount`. The step exists only
   in the UI and goes away when the hold ends.

The legacy `ui/` has been removed; only `ui-next` is affected.

Size: 0.5 day.

## B6. Per-execution time scale for `WAIT` (removed)

Dropped: nothing outside development used it. Timers run in real time; `WaitTaskMapper` is
unchanged.

## B7. Operator operations on a growing definition

### Before

- `restart(workflowId, useLatestDefinitions)` keeps `workflow.getWorkflowDefinition()` unless the
  latest definition is requested, clears the tasks and recreates the workflow. For a native
  execution that definition is the grown one.
- `rerunWF` sets the chosen task back to `SCHEDULED`, removes the tasks after it, and lets the
  decider continue. For a native execution the definition entries after that point would stay,
  and markers that already appended would not run again.
- `retry(WorkflowModel)` reschedules every `FAILED`, `FAILED_WITH_TERMINAL_ERROR` and `TIMED_OUT`
  task. For a native execution that would re-run a failure the code handled.

### Change

1. **Restart.** When the execution is native: load the registered definition for the execution's
   name and version (or the latest when requested), `populateTaskDefinitions`, set it on the
   model, clear `variables`, and `initialize(workflow)`: a fresh `nativeState` with the bootstrap
   not applied, and the handler marker when the class has handlers, each the previous one
   `reset()`. Then proceed as today; the decide that follows offers `<workflowId>|main`. A restart onto a latest definition that is not
   native clears `nativeState`.

2. **Rerun from task `X`.** After the generic rerun removed the tasks scheduled after `X`,
   `NativeRerunPlanner.adjustRerun`: remove from the definition the entries appended
   (`metadata.appendedBy`) by the continuations that run again, with what they hold (`removeAll`);
   the entries after `X` in its own list keep their place and are scheduled again;
   reset `X`'s marker if it has one; reset every marker `planRerun` chose: those applied at or
   after `X`'s `endTime`, named `lane#n` from their tasks' entries, whose entries (by
   `metadata.appendedBy`) the rerun removed, so each continuation runs again; if the definition
   is empty again, reset the bootstrap, which is runnable until it applies. A reset marker is
   `{}` with `retryCount + 1`. Completed JOINs of forks that contain `X` are reopened; the executor saves them and
   queues them only after the rerun task is saved, so a JOIN evaluated at once sees `X` pending.
Nothing saves `X` or those JOINs again once they are queued (`finalizeRerun` saves only the tasks
it resets): a worker can take `X` at once and finish it, and a second save would put SCHEDULED back
over its result after its update removed the queue message. The
   continuation that runs again replays against a definition that ends at `X`, and other lanes
   whose later tasks were removed re-emit them with the same reference names, which are free
   again.

3. **Retry.** `NativeDriver.retry`: if `failedTaskId` names a task that still exists (the code did not
   catch a `TaskFailure`; `completeContinuation` set it from `error.ref`), rerun from it (step 2);
   the cause task is rescheduled, the lane's code runs again from that call. When the code threw,
   the `TERMINATE` mark goes with everything else the continuation that threw drew (`undoThrow`:
   the entries whose `metadata.appendedBy` is that marker, with what they hold): the workflow
   failed in that same completion, so none of it has a task, and the code draws it again. (Should
   one have a task, only the mark and any previews after it, `metadata.previewAfter`, go; the java-sdk
   draws none.) Then (the code threw, or
   diverged from its recording), `rearmLastMain`: the last main-lane marker (the highest `n` on a
   task, or the bootstrap) gets `endTime` 0 (not applied), `leased` false, `retryCount + 1` and
   `done` false; the workflow is `RUNNING` again with `reasonForIncompletion` and `failedTaskId` cleared;
   the workflow is pushed to the decider queue, and that decide offers it. Failed tasks other than the cause are never
   rescheduled: the code consumed their failure already.

4. **Skip.** No code change. For native workflows the operator completes a pending task by
   reference instead.

5. **Pause, resume, terminate.** No change. On terminate, `cancelNonTerminalTasks` cancels pending
   tasks; a leased continuation's completion finds the workflow terminal and is ignored. Pause
   leaves parked lanes parked.

### Edge cases

- Rerun from a task inside a fork branch removes later tasks of sibling branches only when a
  continuation applied at or after `X`'s `endTime` appended them (`planRerun`); what another lane
  started before `X` ended stays. The sibling lanes re-emit what was removed on replay.
- Rerun from a task whose lane has already ended: the reset marker's continuation completes again
  with `done` and the lane's result, as the original did.
- A retried attempt gets the marker of the attempt before, reset, on the next decide
  (`repairAndWake`; `DeciderService.retry` sets `retriedTaskId`); the lease must be on the
  latest attempt, and a completion names the task id it was leased on.

Size: 3 days.

## S1. Idempotency key on the public start

Not on this branch: it is delivered by the standard-workflow PR #1857. On this branch
`WorkflowExecutorOps.startWorkflow(StartWorkflowInput)` does not read `idempotencyKey`.

### Before

`StartWorkflowRequest` carries `idempotencyKey` and `idempotencyStrategy` and `StartWorkflowInput`
copies them; `startWorkflowIdempotent` existed for the agent start path only.

### Change

In `WorkflowExecutorOps.startWorkflow(StartWorkflowInput)`: if `idempotencyKey` is non-blank,
derive `workflowId` from `(name, idempotencyKey)` when the request did not set one, call
`startWorkflowIdempotent`, and apply `idempotencyStrategy`: `RETURN_EXISTING` returns the id;
`FAIL` throws `ConflictException` when the execution existed. Default strategy when the key is set
but the strategy is not: `RETURN_EXISTING`.

Size: 1 day.

## S2. Signals: the message endpoint wakes the handler lane

- `WorkflowMessageQueueResource.pushMessage` (`POST /api/workflow/{workflowId}/messages`) is
  unchanged: it refuses a non-RUNNING workflow with 409 (a full queue with 429), pushes the
  message, and runs `WorkflowExecutor.decide(workflowId)`. That decide finds messages queued and
  offers the handler lane (`repairAndWake`) once no continuation holds the slot; a decide that
  cannot take the lock re-queues the workflow, and the next one offers it. Requires `conductor.workflow-message-queue.enabled=true`; the server logs at
  registration when a native skeleton declares handlers and the queue is disabled.
- The handler poll claims messages with `claim(workflowId, batch, "handlers", n)`, the run number
  as the ordinal; the claim
  fence (the `no-claim-fence` mutant disables it in `JdbcWorkflowMessageQueueDAO`) keeps a stale
  run from taking newer messages. `PullWorkflowMessages` keeps the same claim mechanism for JSON
  workflows (the `destructive-pull` mutant).
- Targeted completion of a `WAIT` by reference already resolves loop-iteration names
  (`ExecutionService.getPendingTaskForWorkflow`); the SDK uses it for `external(..)` waits and human
  tasks. `awaitCondition` waits are completed by the handler completion's `releases` instead.

Size: 0.5 day.

## S3. `JOIN` any-of (removed)

Dropped: no SDK used it.

## Cross-cutting

### Compatibility

- No database schema change. `nativeState` on workflows (markers included) and `continuation` on
  the API `Task` are new JSON fields, null for every other workflow; task rows carry no marker. `TaskType` has no new constants (and none for `CODE` or
  `RECORD`).
- `joinOn: []` after `FORK_JOIN` means live targets only when the definition carries
  `metadata.native`; every other JOIN behaves as before.
- A protocol 1 execution is not readable by this server; the test databases were disposable.

### Security

A fragment is a definition authored by the workflow's own worker, arriving over the task update
endpoint that the worker is already trusted to call. Validation (02 §8) keeps it to registered
types, bounded size, and the execution's own lanes. A fragment can still name any `SIMPLE` task
type, exactly as a definition author can today; that is the existing trust model for definition
authors and workers. The limits prevent accidental runaway growth, not malice.

### Observability

- Metrics named above, all tagged with workflow name.
- Task search shows exactly the code's tasks; `metadata.native` on the definition makes native
  executions easy to identify.
- Log lines at `complete`: workflow id, marker (`run <n>` on the handler lane, then leased,
  applied or not applied, and `retry <retryCount>` when above zero), entries appended; at
  `defer`: the reason; at rejection: the rule.
