# What a workflow means: a TLA+ specification

`Workflow.tla` states what a Conductor workflow means, independent of how the server runs it. It is
the reference that implementations are checked against: the server's decider today.

A workflow is a program: a sequence of tasks. A leaf task is run by someone else: a worker, an HTTP
call, an event, a person, or a wait. Every other task composes tasks:

| Construct | Meaning in the spec |
|---|---|
| sequence | each task starts when the one before it has finished |
| `SWITCH` | runs the one case its value picks; the last case is the default, possibly empty |
| `FORK_JOIN` + `JOIN` | runs its branches in parallel, starting them together. What follows starts when the branches the `JOIN` names have finished; other branches run on |
| `FORK_JOIN_DYNAMIC` | runs a number of copies of one task, chosen at run time, and finishes when all have |
| `DO_WHILE` | runs its body, then goes on or stops |
| `SUB_WORKFLOW` | runs another program; the task takes the child's outcome |
| `TERMINATE` | ends the workflow with the status it names; what started at the same moment is cancelled |

Data is abstract. The world chooses each leaf's answer (completed, failed, failed with a terminal
error) and every choice that depends on data: a switch's case, a dynamic fork's width, a loop's
condition. The spec says what follows from those choices.

Each leaf has its own rules. A failed attempt is retried while its budget lasts (`retryCount`), unless
it failed with a terminal error or its total time budget is spent. When no attempt is left, an optional
task completes with errors and the workflow goes on; otherwise the workflow ends `FAILED`, `TIMED_OUT`
(the task timed out) or `TERMINATED` (the task was cancelled).

Every timeout of a task follows its timeout policy: `timeoutSeconds`, `pollTimeoutSeconds` (no
worker took the attempt), `responseTimeoutSeconds` (the worker stopped reporting) and
`totalTimeoutSeconds` (the budget across all attempts and retry delays). Under `RETRY` the attempt
times out and may be retried; a spent total budget allows no further attempt, so the task then fails
like any other, and an optional one completes with errors. Under `TIME_OUT_WF` the task and the
workflow time out. Under `ALERT_ONLY` nothing changes.

Reaching a node starts, in one step and in the server's order, what the server schedules with it
in one decision: a `SWITCH` with its chosen case's first node; a fork with each branch's first node
and then its `JOIN`; a dynamic fork with its copies and then its `JOIN` (only the `JOIN` when there
are none); recursively. A skipped node is passed over in the same decision: the next node of its
sequence starts instead, past any number of skipped ones. A `DO_WHILE` schedules its body in a
later decision. So a `TERMINATE` at
the head of one branch does not stop the other branches' first tasks from starting; they are then
cancelled. Several `TERMINATE`s can run together this way, and the workflow ends as one of them
says; after one has run, one started in the same decision may run too or be cancelled.

A loop iteration is a scope: the next iteration starts only once everything the last one started has
settled, including fork branches no JOIN waits for. Ending a workflow cancels its running tasks and
terminates the children of its sub-workflow tasks.

Operators can pause, resume, terminate, skip a task that has not run, rerun from the start or from a
task, and retry. A retry gives each task that had not succeeded one new attempt; a rerun runs them
again in place and uses no retry, and cannot start from a skipped task. A `TERMINATE` that ran
ends the workflow again whenever it is reopened, and nothing new starts first (the server's first
decide after the reopen schedules nothing); a skipped one does nothing. A workflow that ends with a failure of its own starts its failure workflow.

## What it promises

| Property | Promise |
|---|---|
| `Justified` | nothing runs unless the program reached it |
| `SequenceOrder` | a node starts only after everything before it in its sequence is over; stated with its own definition of "over", separate from the rules |
| `CopiesWithinWidth` | a dynamic fork makes no more copies than its width |
| `TerminateDecides` | once a `TERMINATE` has run, the workflow ends as it says, unless its parent ended it first |
| `NoAnswerAfterTerminate` | once a `TERMINATE` has run, a running attempt can only be cancelled |
| `ScheduledTogether` | what the server schedules in one decision starts together, in its order: a switch's chosen case after the switch; each branch's first node after its fork and before its `JOIN`; a dynamic fork's copies after it and before its `JOIN`. A node after only skipped ones counts as first |
| `EarlierIterationsSettled` | every task in a loop's finished iterations succeeded |
| `SwitchExclusive` | a switch runs only the case it chose |
| `JoinWaits` | what follows a fork starts only after the branches its `JOIN` names have finished |
| `LoopInOrder` | a loop moves to its next iteration, or stops, only after the current one finished and settled |
| `SkippedNeverRuns` | a skipped task never runs |
| `OptionalOnlyWhenExhausted` | a task completes with errors only when it is optional and failed with nothing left: a terminal error, no retries, or no time |
| `RetryBudget` | a task is retried automatically at most as often as configured |
| `TimeoutsFollowPolicy` | an attempt times out, or a total budget is spent, only under `RETRY` or `TIME_OUT_WF`, and under `TIME_OUT_WF` the workflow times out with it |
| `RetryOnlyWhenAllowed` | an automatic retry follows only an attempt that failed or timed out, with retries and time left |
| `EndedIsQuiet` | nothing runs in an ended workflow |
| `CompletedSound` | `COMPLETED` means everything that started finished, every branch of every fork included, and nothing is left, or a `TERMINATE` that ran said so |
| `FailedSound` | a failed end has a reason: a task with no recovery left, a `TERMINATE`, a timeout, an operator, or the parent ending |
| `OutputSound` | the output comes from the `TERMINATE`, the `outputParameters`, or what was scheduled last: a task, or a fork's `JOIN` |
| `FailureIsNotSuccess` | after a failure, the only way to a successful status is `COMPLETED_WITH_ERRORS` |
| `SubMirrorsChild` | a `SUB_WORKFLOW` task's outcome is its child's |
| `NewRunNewChild` | every new run of a `SUB_WORKFLOW` task gets a new child: the instance created for it in that step, never an earlier one |
| `ParentEndTerminates` | a child its parent ended is `TERMINATED` |
| `ChildrenFollowParent` | a child runs only while its parent's `SUB_WORKFLOW` task waits for it |
| `NeverStuck` | a running workflow with nothing running and nothing to start has finished its body, so it can complete |
| `FailureWorkflowSound` | the failure workflow starts exactly when the workflow ends with a failure of its own, not an operator's or its parent's terminate, and only once per such end |
| `ReopenedEndsAgain` | a workflow reopened with a `TERMINATE` on record starts nothing new before it ends again |
| `EndIsFinal` | an ended workflow stays ended until an operator reruns or retries it |
| `SuccessIsFinal` | a task that succeeded keeps its result until an operator reopens the workflow |
| `ReopenSound` | a retry gives each task that had not succeeded one new attempt; a rerun runs it again in place; both give a fresh time budget and keep what had succeeded, except the task a rerun starts from and a task whose success came after it (it goes back to its attempt before) |
| `PausedIsFrozen` | while paused, nothing starts and nothing is decided; running attempts can still finish |
| `Settles` | if the server keeps going and tasks are answered, every workflow ends, unless it is paused or waits on a paused child |

## How it is checked

**Models.** Each is a small program checked against every behaviour the world and the operators
allow.

| Model | Program | States |
|---|---|---|
| `MC_Compose` | a task retried once; a switch whose default is empty; an optional task; a fork whose `JOIN` waits for one of two branches; a last task | 414 |
| `MC_Loop` | a loop of up to two iterations whose body is a switch and a dynamic fork of up to two optional copies | 2,731 |
| `MC_LoopFork` | a loop around a fork whose first branch ends in a switch and whose `JOIN` waits for that branch only; then a sub-workflow | 1,184 |
| `MC_Sub` | a sub-workflow retried once, whose child may `TERMINATE` as failed; a task; a failure workflow; one operator action | 12,143 |
| `MC_Timeout` | a sub-workflow; a task that can time the workflow out; a workflow timeout; a failure workflow | 194 |
| `MC_Term` | a fork of a task and a `TERMINATE` as failed, then a task; a failure workflow; one operator action | 1,148 |
| `MC_ForkEnd` | a fork of a `TERMINATE` as completed, a `TERMINATE` as failed then a task, and a task; one operator action | 42 |
| `MC_Skip` | a task, a `TERMINATE` as completed, a task; a failure workflow; two operator actions | 21,362 |
| `MC_Dyn` | a dynamic fork of up to two copies of a task retried once, then a task; one operator action | 4,095 |
| `MC_Budget` | a task with a retry and a total budget under `TIME_OUT_WF`, then a task | 30 |
| `MC_Unjoined` | a fork of a task and a loop, joining only the task, then a task | 527 |
| `MC_Ops` | a task with a retry and a total budget; a fork of an optional task with a retry and a total budget and a plain task; a task with timeouts and a total budget under `ALERT_ONLY`; two operator actions of any kind | 101,474 |
| `MC_LoopOps` | a loop of up to two iterations around a switch whose case retries once, then a task; two operator actions of any kind | 23,979 |
| `MC_TermReady` | a fork of a task then a `TERMINATE` as failed, a task then another, and a task; then a task; one operator action. The `TERMINATE` can end the workflow with a task ready but not started | 10,662 |
| `MC_ForkLast` | a task; then, last, a fork of a task retried once and a switch (a task, or nothing): the output comes from the `JOIN` or from the retry | 82 |
| `MC_DynLast` | a task; then, last, a dynamic fork of up to two copies: the output comes from the `JOIN`, also with no copies | 49 |
| `MC_SkipHead` | a task; then, last, a fork of three tasks in a row and a task; two operator actions, such as skipping the first one or two of the row while the first task runs | 41,363 |

**Are the properties able to fail?** `check.py` runs the models, then:

- 72 mutants each break one rule, and each must be caught by a property it names, or must make an
  outcome unreachable that the rule allows.
- 34 witnesses each name an outcome a model must reach: the workflow completes, fails, and times
  out; a branch runs on past its join; a child is terminated with its parent; a reopened workflow
  ends again at its `TERMINATE`, and a task ready with a `TERMINATE` still starts with it in the
  run where it ran; a skipped `TERMINATE` is passed over; the output comes from a fork's `JOIN`
  with a switch's case scheduled with the fork, from an empty dynamic fork's `JOIN`, and from a
  fork's `JOIN` after it passed over skipped tasks at the head of a branch.

**Every program, not chosen ones.** `enumerate.py` generates every program up to a size from all the
constructs and every task kind, and checks each one with all the properties.

On this version: every program up to 3 nodes (1,314) passes, none timed out. The samples of 600
programs of 4 nodes and 400 programs of 3 nodes with one operator action were run on the version
before a decision scheduled what the server schedules with it: none broke a property, and 11 hit
the 15-minute limit and remain unchecked, all of them with an operator action.

**Against a real server.** `server_check.py` runs generated programs on a server as ordinary
workflows. It fixes the world's choices in advance: each attempt's answer, each switch's case (in a loop, one for
each iteration), each loop's iterations, each dynamic fork's width. It answers every task as planned, and some tests then
retry or rerun the ended workflow. TLC then confirms that the server's final state (each task's
status and attempts, the workflow's status, whether the failure workflow started) is one the spec
reaches under those choices. A rerun from a task is checked as a rerun from that task only. An
operator call the server refuses as not allowed in the workflow's state (409) is allowed as doing
nothing; any other error (a missing endpoint or task, no permission, throttling, a server error)
fails the test. A test's answers and choices come from `--seed` alone, so a seed reproduces its
tests; only the names registered on the server differ from run to run. Each test also checks an observation the spec cannot reach, which must not match.

Use a server that can be thrown away, with indexing on: the count of failure workflows comes from
`GET /api/workflow/search`. Each test registers three workflow definitions and its task definitions
under a name that is unique for the run. After a test, the script removes its definitions, and its
executions too when the test matched. The executions of a test that did not match stay on the
server. `--keep-server-data` leaves everything.

**Step by step.** With `--trace-dir`, each test is checked at every step of its run, not by its end
alone. A server started with `-Dconductor.trace.dir=<dir>` (the class `DecideTrace`; off by
default, it changes nothing the server does) appends, after every decide, the workflow's status and
each task's reference, type, `seq`, status and retry count. `TraceView` in `Workflow.tla` gives the
same view of a spec state: its status, what was scheduled in the order it was (each activation's
latest attempt, and each `JOIN`), and each task's status and attempt. The model generated for a test
must go through every state a decide left, in order, and then reach the final state; between two
decides the spec may take any number of steps. A test with no trace fails, and a model TLC cannot
finish in ten minutes is reported unchecked, not passed. Traces changed by hand (two scheduled tasks
swapped, a status changed, a state added) are rejected. On 2026-11-13, 100 of 100 traced tests of up
to 4 nodes, with retries, restarts and reruns, matched at every step (seed 7). Two had not before
the spec described two things the server does on a rerun: forgotten `JOIN`s come back in the order
of their forks, and a task retried after the rerun's task goes back to its attempt before it.

**Server mutants.** `server_mutants.py` shows the step-by-step check catches a server that breaks
the spec. It breaks one rule in the server at a time, builds and starts it with tracing on, and
runs traced tests, which must not all match; then it reverts the change and builds the server
again. On 2026-11-13 it caught 5 of 5:
- a fork scheduling its `JOIN` before its branches (2 of 30 tests);
- a switch scheduling its case before itself (9 of 30);
- a failure leaving running tasks running (3 of 30);
- an end starting two failure workflows (7 of 30);
- a retry after a `TERMINATE` scheduling what was ready (5 of 60).

On this version, before the fix of item 5, 384 of 400 tests matched (200 of 3 nodes, 200 of 4).
The other 16 are server behaviours listed below: 6 of item 1, 2 of item 2, 1 of item 6, and 2 of
item 5 where the loop is the last task. 4 reruns never settled and 1 rerun of a `SUB_WORKFLOW` in a
fork ended in a state the spec does not reach; these fit items 3, 4, 5 and 8 but were not examined
one by one. With item 5 fixed, the same 400 shapes gave 389 matches: no loop mismatch is left
except a rerun of a `SUB_WORKFLOW` inside a loop, which takes item 4's path. The other 10 are 6 of
item 1, 1 of item 6, 1 dynamic-fork rerun (item 3), 1 `SUB_WORKFLOW` rerun (item 4) and 2 reruns
that never settled. With items 1 to 4 and 8 also fixed, all 400 matched. That run had the common rerun path for a
`SUB_WORKFLOW` target, which this tree does not have (item 4); the `SUB_WORKFLOW` rerun mismatches
can show again.

<!-- TODO: verify against live server -->
These counts are not from this version. On this version, a rerun from a `SUB_WORKFLOW` task can end
in a state the spec does not reach, or not settle (item 4, open). `server_check.py` reports such a
test as `known: bug 4` and does not count it as a failure; every other verdict but `reached` fails
the run.

**Reviews.** Three independent reviews, each given only the code and the spec, found rules that
disagreed with the server and properties that could not fail; this version addresses them.

**CI.** The workflow `.github/workflows/workflow-semantics-spec.yml` runs on a pull request that
changes this directory, `core/src/main` or `common/src/main`. It runs `verify.sh`, builds the
server from the commit, starts it, and runs 60 tests of up to 4 nodes with `server_check.py`. The
seed is fixed, so each run has the same programs and tests. It compares final states only. When a
test does not match, the job fails and keeps the server log and the models as an artifact. The full
runs below and the step-by-step check are still run by hand.

To run the checks, download `tla2tools.jar` from the
[TLA+ releases](https://github.com/tlaplus/tlaplus/releases) (versions 1.7.4 and 1.8.0 were used; the
CI job uses 1.7.4, whose files do not change) and run, with
Java 11 or later and Python 3.8 or later (standard library only):

```
TLA2TOOLS=/path/to/tla2tools.jar python3 check.py
TLA2TOOLS=/path/to/tla2tools.jar python3 enumerate.py --size 3 --limit 5000
TLA2TOOLS=/path/to/tla2tools.jar python3 server_check.py --server http://localhost:8099/api --tests 200
```

`TLA2TOOLS=/path/to/tla2tools.jar ./verify.sh` validates the spec in about a minute: every model,
mutant and witness, and 100 generated programs at 20 seconds each. Give it a server URL to add 40
tests against that server. It fails when any of them fails, and `enumerate.py` fails when no program
was checked (a program that times out is unchecked, not passed). The commands above are the full runs, for a final sign-off.

`verify.sh` prints the seed of its generated programs and tests; `SEED=<n> ./verify.sh` runs the
same sample again.

`./run.sh MC_Compose` checks one model.

To start a server for `server_check.py`, from the repository root:

```
./gradlew :conductor-server:bootJar -x test
java -Dconductor.trace.dir=<trace-dir> -jar server/build/libs/conductor-server-<version>-boot.jar --server.port=8099
```

`-Dconductor.trace.dir` is needed only for the step-by-step check; give the same directory to
`server_check.py --trace-dir`. The server uses SQLite and makes its database file in the current
directory.

**What these checks do not show.** TLC checks small programs, within bounds of two loop iterations,
two dynamic copies and two operator actions. Nothing here is a proof for programs of any size.
Some properties still mirror the rule they check (`RetryOnlyWhenAllowed`, `TimeoutsFollowPolicy`,
`FailureWorkflowSound`, `LoopInOrder`, `Justified`, and `ReopenedEndsAgain`, which reads the record
a reopen keeps of a `TERMINATE` on record); for those, the independent evidence is the server
tests. The server tests check only that the server stays within the spec, so a spec that allows too much goes unnoticed.
(Without `--trace-dir` they compare final states only.) They
use no timeouts, pause, skip or operator terminate, and no dynamic fork inside a loop.

## Where the server differs

The spec states the intended meaning; these are places where the server did something else.
All are fixed, except the second half of item 4; each item is marked *(fixed)* or *(partly fixed)*.

**Observed on a running server** by `server_check.py`:

1. *(fixed)* **An optional task that fails last keeps `FAILED`.** When the decision that changes it to
   `COMPLETED_WITH_ERRORS` also completes the workflow, `WorkflowExecutorOps.decide` calls
   `endExecution` before saving the task. An optional task that fails earlier is saved correctly.
2. *(fixed)* **A JOIN can fail the workflow while a branch task still has a retry.** The JOIN sees the failed
   attempt before the retry exists, fails, and the retry is cancelled. It is a race, seen twice; the
   mechanism is inferred from the code.
3. *(fixed)* **A rerun from a task in a fork loses what the other branches scheduled after it.** The rerun
   removes every task with a later `seq` and does not create those again. In a static fork the `JOIN`
   then waits forever. In a dynamic fork the workflow completes without the later copies, or never
   settles.
4. *(partly fixed)* **A rerun from a `SUB_WORKFLOW` task does not run the child again.** Child ids are deterministic,
   so the old child's result is reused; this is fixed. That path also keeps the tasks after it, and resets failed
   ones, so they run at the same time; this is open.
5. *(fixed)* **A rerun from a task inside a loop can hang.** The workflow stays `RUNNING` with nothing running.
6. *(fixed)* **A retry after a `TERMINATE` that failed the workflow ends it `TERMINATED`,** not `FAILED`: the
   cancelled `JOIN` ends the workflow before the `TERMINATE` is looked at.
7. *(fixed)* **A workflow ended `FAILED` with a task still `IN_PROGRESS`, for good.** It looks like a worker's
   poll overwriting the cancellation. Seen once; the mechanism is inferred.
8. *(fixed)* **A rerun from an older attempt of a retried task leaves a fork's `JOIN` waiting forever.** The
   spec has no older attempts, so this is outside it. Seen once. A rerun from such an attempt now
   reruns from the task's latest attempt.

**From reading the code**, not reproduced on a running server:
<!-- TODO: verify against live server -->

9. *(fixed)* **A JOIN after a branch that ends in a SWITCH completes early.** When `joinOn` names the SWITCH,
   `Join.execute` waits for it to be terminal, and `Switch.execute` marks the SWITCH `COMPLETED` as
   soon as it picks a case, while the case's tasks are still running.
10. *(fixed)* **An operator can terminate a workflow that already ended.** `terminateWorkflow(workflowId,
    reason)` refuses only `COMPLETED` and `TERMINATED` workflows, so a `FAILED` or `TIMED_OUT` one
    becomes `TERMINATED`. Likewise, cancelling a `SUB_WORKFLOW` task whose child has just ended sets
    the child to `TERMINATED`.
11. *(fixed)* **A `COMPLETED` workflow can be retried.** `retry` requires only a terminal status.
12. *(fixed)* **The total time budget survives a retry or rerun.** `firstScheduledTime` is copied, so a task
    whose budget was spent times out again at once. In the spec, a reopened task has a fresh budget.
13. *(fixed)* **Skipping can leave the workflow waiting.** Only the decider's sequential path (`getNextTask`)
    passes over a skipped task. Skipping the first task of a switch case or a fork branch stops that
    case or branch, and skipping a `FORK_JOIN` schedules its `JOIN` alone (*inferred*).

**Observed by the step-by-step check:**

14. *(fixed)* **A retry after a failure at a fork can fail the workflow again at once.** `retry`
    reopened a cancelled `JOIN` and put it on the system-task queue before saving the retry. The
    async executor could run the `JOIN` on the stored workflow, where the failed attempt was not yet
    marked retried, and end the workflow again, cancelling the new attempt. A rerun queued the
    `JOIN`s it reopened the same way. Both now save first. Seen once, a dynamic fork whose only copy
    failed; it is a race.
15. *(fixed)* **A rerun task a worker finished at once runs again.** The rerun saved every task of
    the workflow after it queued the rerun task, so a completion by a fast worker in between was
    overwritten with `SCHEDULED`. The rerun task is now left out of that write. Seen once.

**Observed by `server_check.py` with a case for each iteration:**

16. *(fixed)* **A rerun schedules a case that a switch did not take.** The rerun mapped a kept
    switch again from what the switch reads now, and scheduled the tasks of that case. In a loop, a
    later iteration changes what the switch reads. A kept switch now keeps the case on record.

## Decisions

Each of these is a choice about what a workflow means, reviewed and confirmed by the maintainer. The
spec follows the server on all of them; the fresh time budget is what the server does since bug 12
was fixed.

- A loop iteration waits for everything it started, including fork branches no JOIN waits for.
- A `TERMINATE` that ran ends the workflow again when it is retried; only a rerun from before it
  undoes it.
- A retry and a rerun both give a task a fresh total time budget.
- An operator terminating a child ends its parent `TERMINATED` with the cancelled task as the cause,
  so the parent's failure workflow starts.
- The workflow's own timeout can fire while it is paused, whenever something has the server evaluate
  it (a task update, for example); task timeouts cannot. Pausing takes it off the sweeper's queue.
- Terminating a workflow, by an operator or because its parent ended, does not start its failure
  workflow: that is an action taken on the workflow, not a business failure of its
  own.
- A workflow with no `outputParameters` outputs the last scheduled task's output, so with parallel
  branches the output depends on timing. A fork's `JOIN` is scheduled right after what the fork
  schedules with it (each branch's first node, recursively, or a dynamic fork's copies), so when
  nothing is scheduled after those the `JOIN`'s output, the branches' outputs together, is the
  workflow's. After a rerun forgets `JOIN`s, they are scheduled again at the rerun, in the order of
  their forks (an outer fork's `JOIN` before an inner one's, unlike the first run).
- A rerun from a task forgets everything scheduled after it, in time order, not program order: a
  rerun from a task in one branch also redoes tasks another branch scheduled later. A task retried
  after that point goes back to its last attempt before it, which runs again in place.
- A retry counts against the retry budget, so a task retried after using its retries gets one
  attempt and no automatic retries; a rerun does not count.

## Not covered

- Data: variables, `SET_VARIABLE`, inputs and outputs, expressions, and schema validation.
- The statuses of operator tasks themselves (`SWITCH`, `FORK`, `JOIN`, `DO_WHILE`), and evaluation
  errors that fail them: a switch expression or loop condition that cannot be evaluated.
- `DO_WHILE` over `items`, which can run no iteration; nested loops; a `JOIN` whose `joinOn` names a
  task other than a branch's last.
- `EXCLUSIVE_JOIN`, `START_WORKFLOW`, permissive tasks, and rate limits.
- Timeouts on `SUB_WORKFLOW` tasks, and skipping a task inside a loop.
- Rerunning from an operator task or from a task inside a sub-workflow, and retrying or rerunning a
  child on its own.
- Caching, which changes when a task's code runs, not what its answer means.
- The claim that equal answers give equal outcomes. It compares two runs, which TLC cannot check
  directly, and needs a model that runs two copies side by side.
