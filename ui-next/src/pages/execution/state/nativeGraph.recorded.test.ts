import { describe, expect, it } from "vitest";
import { TaskStatus } from "types";
import { withNativeGraph } from "./nativeGraph";
import recorded from "./nativeGraph.recorded.json";

/**
 * Executions a server recorded, cut down to the fields the drawing reads. Each case has the Java
 * code that ran, and what its loops did. `boom` always fails.
 */

const { COMPLETED, COMPLETED_WITH_ERRORS, FAILED, FAILED_WITH_TERMINAL_ERROR } =
  TaskStatus;

const drawnLoops = (execution: any) =>
  Object.fromEntries(
    (withNativeGraph(execution) as any).tasks
      .filter((t: any) => t.taskId.startsWith("native-loop:"))
      .map((t: any) => [
        t.referenceTaskName,
        { status: t.status, iteration: t.iteration },
      ]),
  );

const STOPPED = [
  {
    name: "throws the error again",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          try {
              tasks.other(n);
              if (n == 3) tasks.boom(n);
          } catch (TaskFailure e) {
              tasks.undo(n);
              throw e;
          }
      });
    `,
    execution: recorded.loopThrows,
    ran: { orders: { status: FAILED, iteration: 3 } },
  },
  {
    name: "throws it again, and the code catches it around the loop",
    code: `
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              try {
                  if (n == 2) tasks.boom(n);
                  else tasks.step(n);
              } catch (TaskFailure e) {
                  tasks.undo(n);
                  throw e;
              }
          });
      } catch (TaskFailure e) {
          tasks.other(9);
      }
    `,
    execution: recorded.caughtAround,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 2 } },
  },
  {
    name: "throws it again on the last item",
    code: `
      forEach("orders", List.of(1, 2, 3), n -> {
          try {
              if (n == 3) tasks.boom(n);
              else tasks.step(n);
          } catch (TaskFailure e) {
              tasks.undo(n);
              throw e;
          }
      });
    `,
    execution: recorded.lastItem,
    ran: { orders: { status: FAILED, iteration: 3 } },
  },
  {
    name: "throws it again as another exception",
    code: `
      forEach("orders", List.of(1, 2, 3, 4), n -> {
          try {
              if (n == 2) tasks.boom(n);
              else tasks.step(n);
          } catch (TaskFailure e) {
              tasks.undo(n);
              throw new IllegalStateException("order " + n, e);
          }
      });
    `,
    execution: recorded.wrapped,
    ran: { orders: { status: FAILED, iteration: 2 } },
  },
  {
    name: "throws it again out of a loop in a loop",
    code: `
      forEach("regions", List.of(1, 2, 3), r -> {
          tasks.other(r);
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              try {
                  if (n == 2) tasks.boom(n);
                  else tasks.step(n);
              } catch (TaskFailure e) {
                  tasks.undo(n);
                  throw e;
              }
          });
      });
    `,
    execution: recorded.nested,
    ran: {
      regions: { status: FAILED, iteration: 1 },
      orders: { status: FAILED, iteration: 2 },
    },
  },
  {
    name: "throws it again out of a doWhile",
    code: `
      int[] n = {0};
      doWhile("orders", () -> {
          n[0]++;
          try {
              if (n[0] == 2) tasks.boom(n[0]);
              else tasks.step(n[0]);
          } catch (TaskFailure e) {
              tasks.undo(n[0]);
              throw e;
          }
      }, () -> n[0] < 5);
    `,
    execution: recorded.doWhile,
    ran: { orders: { status: FAILED, iteration: 2 } },
  },
  {
    name: "runs a forEach of one task that fails",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n == 2) forEach("lines", List.of(1, 2), tasks::boom);
          else tasks.step(n);
      });
    `,
    execution: recorded.innerForEach,
    ran: { orders: { status: FAILED_WITH_TERMINAL_ERROR, iteration: 2 } },
  },
  {
    name: "undoes a forEach of one task that fails, and throws it again",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          try {
              if (n == 2) forEach("lines", List.of(1, 2), tasks::boom);
              else tasks.step(n);
          } catch (TaskFailure e) {
              tasks.undo(n);
              throw e;
          }
      });
    `,
    execution: recorded.innerForEachUndone,
    ran: { orders: { status: FAILED, iteration: 2 } },
  },
  {
    name: "runs a repeatUntil that fails",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n == 2) repeatUntil(() -> tasks.poll(9), Poll::done, twice); // both fail
          else tasks.step(n);
      });
    `,
    execution: recorded.repeatUntil,
    ran: { orders: { status: FAILED_WITH_TERMINAL_ERROR, iteration: 2 } },
  },
  {
    name: "undoes a repeatUntil that fails, and the code catches it around the loop",
    code: `
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              try {
                  if (n == 2) repeatUntil(() -> tasks.poll(9), Poll::done, twice); // both fail
                  else tasks.step(n);
              } catch (TaskFailure e) {
                  tasks.undo(n);
                  throw e;
              }
          });
      } catch (TaskFailure e) {
          tasks.other(9);
      }
    `,
    execution: recorded.repeatUntilCaughtAround,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 2 } },
  },
  {
    name: "joins an async lane that fails",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          Future<Integer> a = async(() -> n == 2 ? tasks.boom(n) : tasks.step(n));
          Future<Integer> b = async(() -> tasks.other(n));
          try {
              join(a, b);
          } catch (TaskFailure e) {
              tasks.undo(n);
              throw e;
          }
      });
    `,
    execution: recorded.asyncJoined,
    ran: { orders: { status: FAILED, iteration: 2 } },
  },
  {
    name: "joins an async lane that fails, and the code catches it around the loop",
    code: `
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              Future<Integer> a = async(() -> n == 2 ? tasks.boom(n) : tasks.step(n));
              Future<Integer> b = async(() -> tasks.other(n));
              try {
                  join(a, b);
              } catch (TaskFailure e) {
                  tasks.undo(n);
                  throw e;
              }
          });
      } catch (TaskFailure e) {
          tasks.other(9);
      }
    `,
    execution: recorded.asyncJoinedCaughtAround,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 2 } },
  },
  {
    name: "joins an async lane that started before the loop",
    code: `
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 1; i <= 5; i++) {
          int n = i;
          futures.add(async(() -> n == 2 ? tasks.slow(n) : tasks.step(n))); // slow fails
      }
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              join(futures.get(n - 1));
              tasks.other(n);
          });
      } catch (TaskFailure e) {
          tasks.undo(9);
      }
    `,
    execution: recorded.asyncStartedBefore,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 2 } },
  },
  {
    name: "starts an async lane that only sends an event, and then fails, caught around the loop",
    code: `
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              async(() -> {
                  event("audit").to("conductor").send(Map.of("n", n));
                  return n;
              });
              if (n == 2) tasks.boom(n);
              else tasks.step(n);
          });
      } catch (TaskFailure e) {
          tasks.other(9);
      }
    `,
    execution: recorded.asyncEventFirst,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 2 } },
  },
  {
    name: "throws it again, in an async lane that first started a lane of its own",
    code: `
      Future<Integer> lane = async(() -> {
          async(() -> {
              event("audit").to("conductor").send(Map.of("n", 0));
              return 0;
          });
          forEach("orders", List.of(1, 2, 3), n -> {
              try {
                  if (n == 2) tasks.boom(n);
                  else tasks.step(n);
              } catch (TaskFailure e) {
                  tasks.undo(n);
                  throw e;
              }
          });
          return 1;
      });
      try {
          join(lane);
      } catch (TaskFailure e) {
          tasks.other(9);
      }
    `,
    execution: recorded.asyncLoopAfterEvent,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 2 } },
  },
];

const WENT_ON = [
  {
    name: "handles the error of an item",
    code: `
      forEach("orders", List.of(1, 2, 3, 4), n -> {
          try {
              if (n == 2) tasks.boom(n);
              else tasks.step(n);
          } catch (TaskFailure e) {
              tasks.undo(n);
          }
      });
      tasks.other(9);
    `,
    execution: recorded.handled,
    ran: { orders: { status: COMPLETED, iteration: 4 } },
  },
  {
    name: "handles the error of the last item",
    code: `
      forEach("orders", List.of(1, 2, 3), n -> {
          try {
              if (n == 3) tasks.boom(n);
              else tasks.step(n);
          } catch (TaskFailure e) {
              tasks.undo(n);
          }
      });
      tasks.other(9);
    `,
    execution: recorded.handledLastItem,
    ran: { orders: { status: COMPLETED, iteration: 3 } },
  },
  {
    name: "tries the task again in a loop of its own",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n > 2) return;
          int[] attempt = {0};
          boolean[] done = {false};
          doWhile("attempts", () -> {
              attempt[0]++;
              try {
                  if (n == 2 && attempt[0] == 1) tasks.boom(n);
                  else tasks.step(n);
                  done[0] = true;
              } catch (TaskFailure e) {
                  done[0] = false;
              }
          }, () -> !done[0]);
      });
      tasks.other(9);
    `,
    execution: recorded.triedAgain,
    ran: {
      orders: { status: COMPLETED, iteration: 5 },
      attempts: { status: COMPLETED, iteration: 1 },
      attempts_2: { status: COMPLETED, iteration: 2 },
    },
  },
  {
    name: "runs a repeatUntil that fails once, then passes",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n == 1) tasks.step(n);
          if (n == 2) repeatUntil(() -> tasks.poll(n), Poll::done, threeTimes); // the first fails
      });
      tasks.other(9);
    `,
    execution: recorded.repeatUntilPasses,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "keeps the error, which the code throws after the loop",
    code: `
      TaskFailure[] kept = {null};
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          try {
              if (n == 2) tasks.boom(n);
              else tasks.step(n);
          } catch (TaskFailure e) {
              kept[0] = e;
          }
      });
      throw kept[0];
    `,
    execution: recorded.thrownAfter,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "undoes the work of a task outside it, whose error is thrown after",
    code: `
      try {
          tasks.step(1);
          tasks.boom(0);
      } catch (TaskFailure e) {
          forEach("orders", List.of(1, 2), n -> {
              try {
                  if (n == 2) tasks.boom(n);
                  else tasks.step(n);
              } catch (TaskFailure x) {
                  tasks.undo(n);
              }
          });
          throw e;
      }
    `,
    execution: recorded.undoLoop,
    ran: { orders: { status: COMPLETED, iteration: 2 } },
  },
  {
    name: "starts an async lane that fails, joined after the loop",
    code: `
      List<Future<Integer>> futures = new ArrayList<>();
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n > 2) return;
          tasks.step(n);
          futures.add(async(() -> n == 2 ? tasks.boom(n) : tasks.other(n)));
      });
      try {
          join(futures);
      } catch (TaskFailure e) {
          tasks.undo(9);
      }
    `,
    execution: recorded.asyncJoinedAfter,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "starts an async lane that fails, joined after the loop and thrown again",
    code: `
      List<Future<Integer>> futures = new ArrayList<>();
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n > 2) return;
          tasks.step(n);
          futures.add(async(() -> n == 2 ? tasks.boom(n) : tasks.other(n)));
      });
      try {
          join(futures);
      } catch (TaskFailure e) {
          tasks.undo(9);
          throw e;
      }
    `,
    execution: recorded.asyncJoinedAfterThrown,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "starts an async lane that fails, and no code joins it",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n > 2) return;
          async(() -> n == 2 ? tasks.boom(n) : tasks.step(n));
          tasks.other(n);
      });
      tasks.pause(9);
    `,
    execution: recorded.asyncNeverJoined,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "starts an async lane whose forEach of one task fails, joined after the loop and not caught",
    code: `
      List<Future<Integer>> futures = new ArrayList<>();
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          tasks.other(n);
          futures.add(async(() -> {
              if (n == 2) forEach("lines", List.of(1, 2), tasks::boom);
              else tasks.step(n);
              return n;
          }));
      });
      join(futures);
    `,
    execution: recorded.asyncForEachJoinedAfter,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "only sends events, in an async lane",
    code: `
      async(() -> {
          forEach("audits", List.of(1, 2), n -> {
              event("audit").to("conductor").send(Map.of("n", n));
          });
          return 1;
      });
      tasks.other(9);
    `,
    execution: recorded.asyncLoopOfEvents,
    ran: { audits: { status: COMPLETED, iteration: 2 } },
  },
  {
    name: "handles the error of an item, and only starts async lanes for the later items",
    code: `
      List<Future<Integer>> futures = new ArrayList<>();
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n == 1) tasks.other(n);
          if (n == 2) {
              try {
                  tasks.boom(n);
              } catch (TaskFailure e) {
                  tasks.undo(n);
              }
          }
          if (n > 1) futures.add(async(() -> tasks.step(n)));
      });
      join(futures);
    `,
    execution: recorded.laterItemsOnlyAsync,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "tries a task again until it gives up, and the code throws the error after the loop",
    code: `
      int[] attempt = {0};
      TaskFailure[] error = {null};
      doWhile("attempts", () -> {
          attempt[0]++;
          error[0] = null;
          try {
              tasks.boom(attempt[0]);
          } catch (TaskFailure e) {
              error[0] = e;
              tasks.undo(attempt[0]);
          }
      }, () -> error[0] != null && attempt[0] < 3);
      if (error[0] != null) throw error[0];
    `,
    execution: recorded.retryGivesUp,
    ran: { attempts: { status: COMPLETED, iteration: 3 } },
  },
  {
    name: "sends events that fail, and calls no task for the later items",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n > 2) return;
          event("audit").to("nosuchsink:x").send(Map.of("n", n)); // no such sink
          tasks.step(n);
      });
      tasks.pause(9);
    `,
    execution: recorded.eventFails,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "handles the error of the first item, and starts an async lane for each item that no code joins",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n == 1) {
              try {
                  tasks.boom(n);
              } catch (TaskFailure e) {
                  tasks.undo(n);
              }
          }
          async(() -> tasks.step(n));
      });
      tasks.pause(9);
    `,
    execution: recorded.firstItemHandled,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
  },
];

/** The execution does not show what the loop did: see the table in 03-server-changes.md. */
const DRAWN_WRONG = [
  {
    name: "handles the error of its last task",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          tasks.other(n);
          if (n == 5) {
              try {
                  tasks.boom(n);
              } catch (TaskFailure e) {
                  // ignored
              }
          }
      });
      tasks.other(100);
    `,
    execution: recorded.limitLastTask,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
    drawn: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 5 } },
  },
  {
    name: "handles an error, and all the later items call no task",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          if (n > 3) return;
          try {
              tasks.other(n);
              if (n == 3) tasks.boom(n);
          } catch (TaskFailure e) {
              tasks.undo(n);
          }
      });
      tasks.other(100);
    `,
    execution: recorded.limitLaterItems,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
    drawn: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 3 } },
  },
  {
    name: "throws the error of the last item, caught around the loop",
    code: `
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              try {
                  tasks.other(n);
                  if (n == 5) tasks.boom(n);
              } catch (TaskFailure e) {
                  tasks.undo(n);
                  throw e;
              }
          });
      } catch (TaskFailure e) {
          tasks.other(100);
      }
    `,
    execution: recorded.limitLastItem,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 5 } },
    drawn: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "throws an exception that is not a task's failure, caught around the loop",
    code: `
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              if (n == 3) throw new IllegalStateException();
              tasks.other(n);
          });
      } catch (IllegalStateException e) {
          tasks.other(100);
      }
    `,
    execution: recorded.limitJavaException,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 3 } },
    drawn: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "joins an async lane that had already failed",
    code: `
      Future<Integer> failed = async(() -> tasks.boom(2));
      tasks.slow(0); // the lane fails meanwhile
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              if (n == 2) join(failed);
              tasks.other(n);
          });
      } catch (TaskFailure e) {
          tasks.undo(2);
      }
    `,
    execution: recorded.limitAsyncEnded,
    ran: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 2 } },
    drawn: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "joins an async lane that had already failed, and nothing catches it",
    code: `
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 1; i <= 5; i++) {
          int n = i;
          futures.add(async(() -> n == 2 ? tasks.boom(n) : tasks.step(n)));
      }
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          join(futures.get(n - 1));
          tasks.other(n);
      });
    `,
    execution: recorded.limitAsyncEndedNotCaught,
    ran: { orders: { status: FAILED, iteration: 2 } },
    drawn: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "joins an async lane that started before the loop and fails, and nothing catches it",
    code: `
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 1; i <= 5; i++) {
          int n = i;
          futures.add(async(() -> n == 2 ? tasks.slow(n) : tasks.step(n))); // slow fails
      }
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          join(futures.get(n - 1));
          tasks.other(n);
      });
    `,
    execution: recorded.limitAsyncStartedBeforeNotCaught,
    ran: { orders: { status: FAILED, iteration: 2 } },
    drawn: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 2 } },
  },
  {
    name: "starts an async lane that fails, joined after the loop and not caught",
    code: `
      List<Future<Integer>> futures = new ArrayList<>();
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          tasks.other(n);
          futures.add(async(() -> n == 2 ? tasks.boom(n) : tasks.step(n)));
      });
      join(futures);
    `,
    execution: recorded.limitAsyncJoinedAfterNotCaught,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
    drawn: { orders: { status: FAILED_WITH_TERMINAL_ERROR, iteration: 5 } },
  },
  {
    name: "handles the error of the last item, and the code throws it after the loop",
    code: `
      List<TaskFailure> errors = new ArrayList<>();
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          try {
              if (n == 5) tasks.boom(n);
              else tasks.step(n);
          } catch (TaskFailure e) {
              tasks.undo(n);
              errors.add(e);
          }
      });
      if (!errors.isEmpty()) throw errors.get(0);
    `,
    execution: recorded.limitErrorsCollected,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
    drawn: { orders: { status: FAILED, iteration: 5 } },
  },
  {
    name: "joins an async lane that handles its own error in the last item",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          Future<Integer> a = async(() -> {
              try {
                  return n == 5 ? tasks.boom(n) : tasks.step(n);
              } catch (TaskFailure e) {
                  return 0;
              }
          });
          Future<Integer> b = async(() -> {
              tasks.other(n);
              return tasks.other(n);
          });
          join(a, b);
      });
      tasks.other(9);
    `,
    execution: recorded.limitAsyncHandlesItsOwn,
    ran: { orders: { status: COMPLETED, iteration: 5 } },
    drawn: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 5 } },
  },
  {
    name: "joins an async lane whose forEach of one task fails, and nothing catches it",
    code: `
      forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
          Future<Integer> lane = async(() -> {
              if (n == 2) forEach("lines", List.of(1, 2), tasks::boom);
              else tasks.step(n);
              return n;
          });
          join(lane);
      });
    `,
    execution: recorded.limitAsyncForEachJoined,
    ran: { orders: { status: FAILED, iteration: 2 } },
    drawn: { orders: { status: COMPLETED, iteration: 5 } },
  },
  {
    name: "throws it again, and a finally around the loop calls a task",
    code: `
      try {
          forEach("orders", List.of(1, 2, 3, 4, 5), n -> {
              try {
                  if (n == 3) tasks.boom(n);
                  else tasks.step(n);
              } catch (TaskFailure e) {
                  tasks.undo(n);
                  throw e;
              }
          });
      } finally {
          tasks.other(9);
      }
    `,
    execution: recorded.limitFinally,
    ran: { orders: { status: FAILED, iteration: 3 } },
    drawn: { orders: { status: COMPLETED_WITH_ERRORS, iteration: 3 } },
  },
  {
    name: "tries a task again until it gives up, and nothing is called before the code throws the error",
    code: `
      int[] attempt = {0};
      TaskFailure[] error = {null};
      doWhile("attempts", () -> {
          attempt[0]++;
          error[0] = null;
          try {
              tasks.boom(attempt[0]);
          } catch (TaskFailure e) {
              error[0] = e;
          }
      }, () -> error[0] != null && attempt[0] < 3);
      if (error[0] != null) throw error[0];
    `,
    execution: recorded.limitRetryNoTask,
    ran: { attempts: { status: COMPLETED, iteration: 3 } },
    drawn: { attempts: { status: FAILED_WITH_TERMINAL_ERROR, iteration: 3 } },
  },
  {
    name: "is in a plain for, which is not recorded, so its first two runs are drawn as one",
    code: `
      for (int order : new int[] {1, 2, 3}) {
          int[] attempt = {0};
          boolean[] charged = {false};
          try {
              doWhile("attempts", () -> {
                  attempt[0]++;
                  try {
                      if (order == 2) tasks.boom(order);
                      else tasks.step(order);
                      charged[0] = true;
                  } catch (TaskFailure e) {
                      if (attempt[0] == 3) throw e;
                  }
              }, () -> !charged[0]);
          } catch (TaskFailure e) {
              // go on with the next order
          }
      }
    `,
    execution: recorded.limitPlainFor,
    ran: {
      attempts: { status: COMPLETED, iteration: 1 },
      attempts_2: { status: COMPLETED_WITH_ERRORS, iteration: 3 },
      attempts_3: { status: COMPLETED, iteration: 1 },
    },
    drawn: {
      attempts: { status: COMPLETED_WITH_ERRORS, iteration: 3 },
      attempts_2: { status: COMPLETED, iteration: 1 },
    },
  },
];

const byName = <T extends { name: string }>(cases: T[]) =>
  cases.map((c) => [c.name, c] as const);

describe("a recorded loop", () => {
  it.each(byName(STOPPED))(
    "stops when its body %s",
    (_, { execution, ran }) => {
      expect(drawnLoops(execution)).toEqual(ran);
    },
  );

  it.each(byName(WENT_ON))(
    "goes on when its body %s",
    (_, { execution, ran }) => {
      expect(drawnLoops(execution)).toEqual(ran);
    },
  );

  it.each(byName(DRAWN_WRONG))(
    "is drawn wrong when its body %s",
    (_, { execution, drawn }) => {
      expect(drawnLoops(execution)).toEqual(drawn);
    },
  );
});
