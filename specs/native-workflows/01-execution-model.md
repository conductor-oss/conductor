# 01. Execution model

This document states what the server guarantees to the SDK. The mechanisms that provide each
guarantee are in [03-server-changes.md](03-server-changes.md).

## 1. The definition grows

A native workflow is registered with `metadata.native` naming the class and method, the
continuation timeout and whether the class declares `@Signal`, `@Update` or `@Query` methods
(`handlers`); its code type is `<workflow>.v<version>.code`. The definition holds a task list the
SDK **discovered** from the code (`Registration.skeleton` → `Replayer.discover`):
read from the compiled workflow method without running it (`CodeReader`), every call becoming a
definition entry under the plain reference name an execution would allocate, `switchOn` switches
with all their cases, `async` blocks as `FORK_JOIN` + `JOIN`, `doWhile`, `forEach` and `repeatUntil`
as `DO_WHILE`. Plain Java `if`, `switch` and loops are code, not steps: their calls are read once, in
place, with no `SWITCH` or `DO_WHILE` around them. When the code cannot be
read the list is empty and the SDK logs why. The same list is the execution's **graph**: kept in
`metadata.native.graph`, copied into the execution at start and never changed after. The definition also carries `inputParameters`. `WorkflowDef` still accepts an empty task
list when `metadata.native` is present, which is what the test harness registers.

The discovered tasks are the definition view and the inventory; they are not what runs.
`NativeContinuationService.initialize`, at start and at restart, clears the execution's own copy of
the definition's tasks (`WorkflowModel.workflowDefinition`), so every execution starts empty and
its copy grows as the code runs, holding exactly the tasks the code called. That copy, the **run
list**, is what the execution page draws (03, UI). The graph is what a host compares its own code
with before it replays an execution (`StartedDefinition.difference`), to hold one its code no
longer matches. The registered
definition never changes; the per-execution copy does. A definition shows what the code can do; an
execution shows what it did.

At start, `NativeContinuationService.initialize` gives the execution its engine state,
`WorkflowModel.nativeState`: a `bootstrap` marker (always `main` #1, runnable until it applies)
and, when the class has handlers, a `handlers` marker (run 1). The decide that follows the start
offers the bootstrap: a message with id `<workflowId>|main` is pushed to the continuation queue,
and a worker runs the first continuation.

The growth rule: when a continuation completes, the `fragment` in its output is inserted into the
execution's definition immediately after the task the lane paused on, wherever that task sits:
top level, inside a `FORK_JOIN` branch, inside a `SWITCH` case (`NativeDefinitionEdits.insertAfter`, which
descends into `forkTasks`, `decisionCases`, `defaultCase` and `loopOver`). One exception: an entry that
carries `metadata.after` starts a run inserted after the entry it names instead
(`NativeFragmentValidator.anchorOf`). The SDK sets it when the lane paused inside a
`switchOn` case and the case body has since returned, so the code after the switch lands after the
switch rather than inside the case it paused in. An anchor that names no entry in the definition
is a rejected fragment, and the workflow fails. The bootstrap's fragment, which has no task before
it, is appended at the top level. The awaited task
is then marked `executed = false`, so the decider evaluates it again and `getNextTask` finds the
appended entries after it; the first of them is scheduled in that decide. No task row is written
for the pause itself.

The definition is persisted with the workflow row by `updateWorkflow`. When a completion is
applied, the workflow row (definition, variables, `nativeState` with every marker) is written in
one write, then the awaited task, set to be evaluated again, so a fragment is never recorded as
applied without being in the definition.

## 2. Lanes and continuation markers

A lane is one thread of code. The `@Workflow` method is the main lane. Each `async` block is a
lane. The handler lane runs the signal and update handlers. A lane pauses when it needs a result
from the server. The pause is not a task: it is a `continuation` marker on the last entry the lane
appended, the task it waits on. The SDK puts `metadata.continuation = n` on that entry (its lane is
the entry's `metadata.lane`), and the decide that schedules the task gives it a new marker, stored
as `{}` on the workflow row (`nativeState.markers`, by task id) and shown on the task by the API.
Which continuation the marker is stays on the entry: the marker holds
only its progress. A JOIN, a DO_WHILE and a WAIT carry it like a worker task does, since the code
pauses on them too.

Example, the kitchensink's odd path. After `task_2` the main lane reaches
`switchOn("switch_oddEven", oddEven.oddEven())`, takes case `"1"`, runs until `join(wf3, wf4)` and its continuation
completes with (reference names as the SDK derives them; the JSON kitchensink calls them
`oddEvenDecision`, `forkx` and `join2`):

```
SWITCH switch_oddEven, switchCaseValue "1"
  case "0": task_4_if_0, fanout1_if_0, fanout1_if_0_join  (metadata.preview true; no marker)
  case "1":
    FORK_JOIN fork
      branch 0: task_10  (continuation {lane fork_1.0, n 1})
      branch 1: task_11  (continuation {lane fork_1.1, n 1})
    JOIN fork_join, joinOn [] (live targets), continuation {lane main, n 4}
  defaultCase: (empty: `otherwise` throws before any call)
```

The switch is the only top-level entry of that fragment; the fork and the join sit inside the case
the value took, because the case's calls were placed there: the case body is a lambda the SDK
runs, so every call it makes belongs to that case. Only `switchOn` makes a SWITCH; a plain Java
`if` or `switch` is code, and the run list holds the calls of the arm the code took, in order,
with nothing around them. The untaken case `"0"` is not empty: the SDK previews it (see below) and it shows what its arm would have called,
`task_4_if_0` and the fan-out `fanout1_if_0` with its join, as preview entries.

**Preview entries.** When the SDK first emits a `switchOn` switch, every untaken case (and the default arm,
when a declared case was taken) is read from its compiled code, without running it, to find the
calls it would make (`Replayer.previewOf`, `CodeReader`). Those calls arrive as ordinary
entries inside the untaken case's list, with `metadata.preview: true`, reference names
`<base>_if_<caseKey>`, no `metadata.continuation` and no `optional`. The server treats them as it
treats any fragment entry: they are validated (02 §8: unique references, known types, `lane`),
count toward the size limits, and are inserted with the switch. They are never scheduled, because
the `SWITCH` takes another case; they exist so the execution shows every branch's work, as a JSON
switch does.

When `task_10` completes, the decider evaluates it, which makes its continuation runnable, and a
decide offers it: a message with `task_10`'s id goes to the continuation queue. A worker polls it, lane `fork_1.0` resumes,
calls the child workflow, pauses, and completes the continuation with:

```
fragment: SUB_WORKFLOW sub_flow_1  (continuation {lane fork_1.0, n 2})
```

which is appended inside branch 0 after `task_10`. Branch 1 is untouched and progresses at its own
pace. When a lane returns, the continuation on its last task completes with `done: true` and an
empty fragment; the marker is applied with `done`, and the branch's last task is terminal.
`fork_join` completes when every branch's current last task is terminal and settled (section 6),
and the main lane's marker on `fork_join` becomes runnable. That continuation resumes inside case
`"1"`; the arm ends, and the first call after the switch (`get_es_1`) is emitted with
`metadata.after: "switch_oddEven"`, so the server inserts it after the switch at the top level,
not after `fork_join` inside the case.

Where a continuation stands is derived from its marker and its task, not stored (02 §5):

| State | Derived from | Meaning | Leaves it when |
|---|---|---|---|
| waiting | not applied or leased; the task has not ended | the task is not terminal yet | the decider evaluates the terminal task |
| runnable | not applied or leased; the task has ended and been evaluated (`executed`) | the code must run; it waits for the execution's slot | a decide offers it (`repairAndWake`) |
| leased | `leased` | offered at its `retryCount`; a worker holds its message until the continuation timeout, then the queue redelivers the same offer | a completion with that `n` and `retryCount`: it applies, or the attempt is deferred (`retryCount + 1`, offered again) |
| applied | `endTime > 0` | the continuation ran and its fragment was appended after this task | never; a rerun resets the marker, so the continuation runs again |

The bootstrap is runnable until it applies; the handler lane is runnable while messages are queued.

Guarantees:

- Lanes never wait for each other except at a `JOIN`: the code's `join(...)`, or its
  `Future.get()` on a branch.
- A continuation inside a `FORK_JOIN` branch becomes runnable when its task completes,
  independent of other branches.
- A fragment pauses each lane at most once: the server refuses a fragment in which one lane
  carries two markers.
- A retried attempt of a task copies the marker reset (`retryCount + 1`), so the continuation
  runs after the attempt that finishes.

## 3. Any worker can run any continuation

Continuations are fully distributed. The continuation queue of an execution is the shared queue
of its code type, and any worker polling it can lease any continuation: the recording on the
server is all a worker needs, so nothing an execution needs lives on the machine that last ran it.

The task domains a run is started with do not apply to workflow code.
`NativeContinuationService.queueName` is always the shared queue of the code type, also for a run
started with a `taskToDomain` entry for the code type or for `*`: such a map routes the run's
tasks, never its continuations. A new `@Workflow(version)` gets its own code type, and so its own
queue.

**Pinning.** A worker may keep an execution's code in memory between continuations, parked where
it paused, so that the next continuation wakes it instead of replaying the method. That only helps
if the next continuation reaches that worker, so the execution is pinned to it, as a preference and
never as ownership:

- The worker names a task domain of its own and polls the code type in it. A completion that
  leaves the code parked carries `pin`: that domain, and a stamp the worker chose. When the
  completion applies, `nativeState.pinnedTo` and `nativeState.stamp` are set from it
  (`NativeContinuationService.pin`); a completion without `pin` clears both.
- An offer for a pinned execution goes to the pinned queue, `<domain>:<codeType>`, when that domain
  polled within `conductor.app.activeWorkerLastPollTimeout` (10 seconds), as an active task domain
  is told; applying a completion with `pin` counts as a poll. The same message is pushed to the
  shared queue with a delay of `conductor.app.nativeWorkflow.pinTimeout` (5 seconds), so a worker
  that died or stalled delays the execution by that long at most (`offerTo`, `push`). A domain
  that has not polled lately is skipped: the offer goes to the shared queue alone.
- A lease from the pinned queue gives the worker the pin timeout again to complete: the shared
  message becomes visible that long after the lease (or after the continuation timeout, if that is
  shorter). A worker killed while its poll is open on the server takes a message it never sees, so
  the wait is bounded as for a worker that never polled; a worker that is alive but slower than
  that is run twice, and the first completion applies. A lease from the shared queue removes the
  message from the pinned queue (`lease`). A completion removes both.
- The lease hands out the execution's `stamp` and its variables on the marker
  (`TaskContinuation.handedOut`; never stored). A worker continues parked code only when the stamp
  is the one it sent last, which says that its completion was the last to apply and that nothing
  has changed what the code did since. Anything else replays: a rerun, a retry of the code and a
  rejected fragment clear the stamp (`unpin`), a restart starts without one, and another worker's
  completion replaces it. A handler run changes variables, not what the code did, and leaves the
  pin and the stamp.

Correctness never depends on the pin. Two workers handed the same offer is already the redelivery
case below, and a worker whose parked copy is not current finds another stamp and replays.

Failover:

1. A worker dies while holding a lease. On the shared queue the message was left unacknowledged
   for `continuationTimeoutSeconds` (default 30), so the queue redelivers it when the lease expires
   and the next poll is handed the same offer, at the same `retryCount`.
2. A worker is alive but slow. Same as 1 for that continuation: both workers run the same offer.
   The first completion applies (or is deferred, which adds one to `retryCount`); `complete`
   refuses the later one with `ConflictException` (HTTP 409): the marker is no longer leased at
   that `retryCount`.

Whichever worker leases a continuation replays the method from the top (an SDK mechanism) against
the applied markers and the task list, unless it holds the execution parked and the stamp it is
handed is the one it sent last (pinning, above). For the replay to be exact the server keeps every applied
continuation's record on its marker (`endTime`, the order replay follows, `recorded`,
`resumedWith`, `done`), every task's output, and the bootstrap's record on the workflow, with an
`endTime` of its own, the earliest. Handler runs are not replayed;
their effect is in the variables.

Exactly-one-writer per continuation is provided by the offer: only a decide, under the lock it
already holds, offers a continuation (marker leased at its `retryCount`, which goes up each time
an attempt ends without applying), and a completion must name the continuation's `n` (from its
entry) and the offer's `retryCount`, and find the marker still leased. The poll takes no lock and writes
nothing. Two workers handed the same offer (a redelivery) run the same replay; the first completion
applies, the other gets 409 and stops.

One continuation of an execution runs at a time, across all hosts. Reference names and recorded
values are allocated from what a replay saw, so two lanes running at once on different machines
could pick the same names. The leased marker is the current offer:
the server keeps no other record of the slot. A decide offers the slot to one runnable continuation at a time (`repairAndWake`): the
handler lane while messages are queued, else the bootstrap until it applied, else the one whose
task ended first. A deferred continuation keeps its turn: it is offered again at once and holds
the slot through its backoff (one waiting for the handler lane does not, section 5). A poll
drops any message that is not the one offered. `complete` releases the slot whatever the outcome,
and the decide it runs in offers the next. A holder that dies leaves its message to the queue's
redelivery after the continuation timeout, and the next worker runs the same offer. Tasks are unaffected and still run in parallel.

## 4. Variables

`@Variable` fields are workflow variables. A completion may carry `variables`, the lane's
`@Variable` values after the continuation, and `resumedWith`, the values it started from. The
server applies `variables` as sent, under the same size limit `SetVariable` enforces
(`maxWorkflowVariablesPayloadSizeThreshold`, 256 KB). There is no conflict check: one continuation
of an execution runs at a time (section 3), so what it read is what is there when it applies. The
applied `resumedWith` is kept on the marker, so a replay restores each continuation's variables to
what it saw the first time.

The handler lane runs on an instance restored from the current variables and completes with
`variables` and `resumedWith` too.

Variables hold only `@Variable` fields. Every handled message, with an update's reply, lives in
`nativeState.replies`, not in the variables.

## 5. Handlers

When the class has handlers, `nativeState.handlers` is the handler lane's marker; no task is
scheduled for it. A signal, update or query is a message pushed to the execution's message queue
(`POST /api/workflow/{workflowId}/messages`, `WorkflowMessageQueueResource`). The endpoint pushes
the message and runs a decide (`WorkflowExecutor.decide(workflowId)`), and that decide finds
messages queued and offers the handler lane once no continuation holds the slot (`repairAndWake`).
A worker's poll
hands out the offered marker and claims up to 10 messages from the message
queue under claimant `handlers` with ordinal `n`; the messages arrive in the handed task's
`inputData.messages`. The worker runs the handlers between pauses of the other lanes and completes
with the changed variables, `replies` and `releases`. The server then installs a fresh
`handlers` marker with `n + 1`.

Guarantees:

- Messages pushed before any worker exists are buffered in the queue; every decide that finds
  messages queued offers the handler lane first (`repairAndWake`), so an early signal is not
  lost.
- A handler run claims its messages under its number. A re-run of the same continuation gets the
  same messages; the next run's claim deletes them. The claim is fenced by `n`, so a stale run can
  never take newer messages.
- The handler lane never appends a fragment (its `fragment` is empty). Its effects are variable
  changes, replies, the de-duplication list, and `releases`: the `WAIT` tasks of `awaitCondition`
  whose condition now holds, which the server completes with the given output in the same write,
  inside the decide that applies the completion.
- A main-lane completion that would end the execution successfully is deferred while the handler
  marker is leased or messages are still queued, so an acknowledged signal is never discarded by a
  completion. The workflow's `reasonForIncompletion` starts with `waiting for handlers: ` and the
  continuation is not re-queued (`Completion.waitsForHandlers`): competing for the
  one-continuation slot, it could win every time and the signal would never run. `repairAndWake`
  offers the handler lane before any other continuation while messages are queued, so the main
  lane is offered again once the slot is free and none are.

The handler lane requires `conductor.workflow-message-queue.enabled=true`. Without handlers,
`nativeState.handlers` is null and no message is ever claimed.

## 6. Joins

A `JOIN` that follows a `FORK_JOIN` and declares no `joinOn` joins on whatever each branch
currently ends with, evaluated every time the join is checked (03, change B3). A branch is settled
when its last task is terminal (for a branch ending in a `SWITCH`, the last task of the case it
took, at any depth, since a `SWITCH` finishes as soon as it has chosen) and either carries no marker or carries an applied marker with
`done` (`NativeWorkflows.lanesSettled`). A marker not yet applied
means the lane has more to append; an applied marker that did not end the lane means the branch's
real last entry is not this one yet in the copy of the definition being read. A JOIN whose fork is
missing from the definition it reads waits for the next evaluation. Failure semantics of
`Join.execute` are unchanged: `optional` on the branch's current last task applies.

`async` does not make the code wait. Lanes still running when the code next does something durable
are forked with a `JOIN` marked `metadata.detached`, which completes at once, and the code carries
on. `join(p)` or `p.get()` on a lane already running adds its own `JOIN`, `join`, whose
`metadata.waitFor` lists the lane ids it waits for. Such a `JOIN` can sit anywhere after its fork.
A lane's targets include what it started: each branch end, and the branch ends of any fork inside
it, so a wait bubbles up through nested lanes. Lanes never joined still run: the execution completes
only when no task has a continuation left to apply. A lane nothing joins can fail without failing
the execution; a join on it raises the failure in the code that joins.

## 7. Completion and failure

- The main lane ends when its continuation completes with `done: true`. With `result`, the engine
  completes the workflow with that output (`completeWorkflow`). With `error`, it fails the
  workflow through `terminate(workflow, TerminateWorkflowException(error.message, FAILED,
  causeTask))`, where `causeTask` is the task named by `error.ref`: for an uncaught `TaskFailure`
  the task that failed, put back to the status it failed with; for an exception the code threw, a
  `TERMINATE` entry the SDK appends where the code threw, which the server records as a FAILED task
  and never schedules (`NativeContinuationService.causeTask`). `reasonForIncompletion`,
  `failedTaskId`, the failure workflow and the status listeners behave as for any failed workflow.
  That entry is the only `TERMINATE` a fragment may hold: any other is refused.
- `checkForWorkflowCompletion` never completes a native workflow on its own: a definition with no
  tasks yet, or with every task terminal while a marker is runnable or leased, is not complete.
- An `async` lane that throws completes its continuation with `done: true` and an `error` object;
  the exception is raised in the lane that calls `get()`. The server sees data, not failure.
- A `switchOn` whose value matches no declared case and has no `otherwise` throws
  `WorkflowFailedException` in the code (`switch <name> has no case for <value>`); the lane ends
  with `done` and `error` like any uncaught exception, and the workflow fails with that message.
- Task failures reach the code, after the usual retries. Every task a lane waits on is retried per
  its task definition like any Conductor task: worker tasks with three retries and exponential
  backoff by default (configurable on `@WorkerTask`), HTTP and LLM steps with the same policy
  through an inline task definition. Each task is emitted with `optional: true`, so when its
  retries are exhausted `DeciderService.retry` returns empty instead of terminating the workflow,
  and the task is evaluated, which makes the lane's marker runnable. As for any optional task, the
  decider sets it to COMPLETED_WITH_ERRORS. For native workflows it records how the task failed
  (FAILED, FAILED_WITH_TERMINAL_ERROR, TIMED_OUT) in the task's output under
  `conductor.failedStatus`, so the code receives the true outcome as `TaskFailure`. If the code does not catch it, the lane ends with `done` and `error` (with
  `error.ref` naming the task), so an unhandled failure still fails the workflow, one continuation
  later. A worker that throws `NonRetryableException` fails the task terminally, with no retries.
- Timeouts follow the same path when the task definition's timeout policy is `RETRY`.
  `TIME_OUT_WF` terminates the workflow regardless of `optional`, so the SDK never uses it for
  tasks native code waits on; a `human(...).await(timeout)` is a HUMAN task with an inline
  definition: `timeoutSeconds` equal to the timeout, `timeoutPolicy: RETRY` and `retryCount: 0`.
- Fire-and-forget tasks (`EVENT`, `START_WORKFLOW`) are optional too; their failure is visible in
  the UI but never reaches the code, which has moved on.
- A replay that diverged from the recording holds the execution: the worker completes with
  `FAILED_WITH_TERMINAL_ERROR`, the marker's lease is released with `retryCount + 1`, the
  workflow's `reasonForIncompletion` is set to `diverged: ...`, and it is offered again with
  backoff until a compatible build runs it.
- An invalid completion fails the workflow: the server rejects it (unknown protocol, duplicate reference name, unsupported type, size limit,
  missing lane, malformed marker, two markers for one lane). The marker is recorded applied with
  `done`, and the workflow fails with the message as the reason. A completion with
  status `FAILED` (an unexpected exception in the worker) releases the lease instead
  (`worker reported FAILED`), and the continuation runs again.
- Operators keep their tools. Restart, rerun from a task, retry and terminate work on native
  executions with native-aware semantics (03, change B7): restart begins from the registered
  skeleton with a fresh `nativeState`, and so does a rerun that names no task; rerun from a task
  runs that task again and undoes what the code did after it ended: every continuation applied
  after that moment runs again, the entries those continuations appended go with their tasks
  (each entry's `metadata.appendedBy` names the continuation that appended it), and the tasks
  after it in its own list are scheduled again. What another lane started before the task ended
  stays, so a rerun from a task in one branch of a fork does not run the other branch's tasks
  again; joins whose code runs again wait again, and the untaken cases a switch draws stay. In a
  loop the server runs (`forEach`, `repeatUntil`), a rerun from a task in iteration k reopens the
  loop at k: the rest of that iteration and the later ones run again, as the loop decides. A
  rerun from a `SWITCH`, `FORK` or `JOIN` task is refused, because where the flow goes there
  belongs to the code (rerun from a task before it, or inside it); retry of a workflow that failed through an
  uncaught `TaskFailure` reruns from the task that failed, and never re-executes a failure the code
  already handled; retry after the code itself failed runs the main lane's last continuation
  again.

## 8. What the server does not do

- It does not run user code, interpret the fragment beyond validating it, or know what a lane is
  beyond the `lane` label in each entry's metadata and the markers.
- It does not detect divergence on replay; that is the SDK's job, using the markers and the task
  list. A switch the recording decided takes the recorded case on replay whatever the code now
  computes (the SDK logs a warning); only a recorded case the code no longer declares is a
  divergence.
- It knows a `SWITCH` was decided in code only by its evaluator: the entry arrives with
  `evaluatorType: native-code` and `inputParameters.switchCaseValue` already fixed to the taken
  key; the `native-code` evaluator reads that value, so `SwitchTaskMapper` selects the case whose entries the code scheduled and records
  `outputData.selectedCase` and `evaluationResult` as for any switch. It does not know what
  `metadata.preview` means either: the preview entries in untaken cases are definition entries the
  switch never reaches, exactly like the untaken branches of a JSON switch.
- It does not need `continue-as-new`, history limits or replay of its own.
