import isNil from "lodash/isNil";
import {
  COUNT_DOWN_TYPE,
  ExecutionMachineContext,
  ExecutionTabs,
} from "./types";
import { HttpStatusCode } from "utils/constants/httpStatusCode";
import { DoneInvokeEvent } from "xstate";
import { isAgentWorkflowExecution as isAgentWorkflowExecutionHelper } from "../helpers";
import { SetSelectedTaskEvent } from "../RightPanel";
import { iterationsHolding, lastPassOf } from "./executionMapper";

const WOKFLOW_TERMINATED_STATUS = [
  "COMPLETED",
  "FAILED",
  "TIMED_OUT",
  "TERMINATED",
];

export const canWorkflowChangeState = (context: ExecutionMachineContext) =>
  !WOKFLOW_TERMINATED_STATUS.includes(context?.execution?.status || "") &&
  !isNil(context.execution);

export const isExecutionTerminated = (context: ExecutionMachineContext) =>
  context?.execution?.status === "TERMINATED";
export const isExecutionCompleted = (context: ExecutionMachineContext) =>
  context?.execution?.status === "COMPLETED";
export const isExecutionFailed = (context: ExecutionMachineContext) =>
  context?.execution?.status === "FAILED";
export const isExecutionTimedOut = (context: ExecutionMachineContext) =>
  context?.execution?.status === "TIMED_OUT";
export const isExecutionPaused = (context: ExecutionMachineContext) =>
  context?.execution?.status === "PAUSED";

export const isTaskListTab = ({ currentTab }: ExecutionMachineContext) =>
  currentTab === ExecutionTabs.TASK_LIST_TAB;

export const isAgentExecutionTab = ({ currentTab }: ExecutionMachineContext) =>
  currentTab === ExecutionTabs.AGENT_EXECUTION_TAB;

/**
 * Gate for the "Agent Execution" debugger tab — only agent-classified
 * executions (Conductor-Agents-compiled workflows) get the tab/default-tab treatment;
 * regular workflows keep Diagram as the default view.
 */
export const isAgentWorkflowExecution = (context: ExecutionMachineContext) =>
  isAgentWorkflowExecutionHelper(context?.execution);

export const isTimeLineTab = ({ currentTab }: ExecutionMachineContext) =>
  currentTab === ExecutionTabs.TIMELINE_TAB;

export const isTimeWorkflowInputOutputTab = ({
  currentTab,
}: ExecutionMachineContext) =>
  currentTab === ExecutionTabs.WORKFLOW_INPUT_OUTPUT_TAB;

export const isJsonTab = ({ currentTab }: ExecutionMachineContext) =>
  currentTab === ExecutionTabs.JSON_TAB;

export const isSummaryTab = ({ currentTab }: ExecutionMachineContext) =>
  currentTab === ExecutionTabs.SUMMARY_TAB;

export const isInfinityCountdown = (context: ExecutionMachineContext) =>
  context?.countdownType === COUNT_DOWN_TYPE.INFINITE;

export const isUseGlobalMessage = (
  __: ExecutionMachineContext,
  event: DoneInvokeEvent<{
    originalError: Response;
    errorDetails: { message: string };
  }>,
) => event?.data?.originalError?.status === HttpStatusCode.Forbidden;

export const isNotFound = (
  __: ExecutionMachineContext,
  event: DoneInvokeEvent<{
    originalError: Response;
    errorDetails: { message: string };
  }>,
) => event?.data?.originalError?.status === HttpStatusCode.NotFound;

/** The iterations that draw a task selected outside the diagram (the task list, the timeline). */
export const iterationsToSelect = (
  context: ExecutionMachineContext,
  event: SetSelectedTaskEvent,
) =>
  iterationsHolding(
    context.execution?.tasks,
    // the page's own copy of the task: the task list's rows are fetched from the server apart
    context.execution?.tasks?.find(
      (t) => t.taskId === event.selectedTask?.taskId,
    ) ?? event.selectedTask,
  ).filter(
    (s) =>
      s.selectedIteration !==
      (context.doWhileSelection?.find(
        (c) => c.doWhileTaskReferenceName === s.doWhileTaskReferenceName,
      )?.selectedIteration ??
        lastPassOf(context.execution?.tasks, s.doWhileTaskReferenceName)),
  );

export const isSelectedTaskInOtherIterations = (
  context: ExecutionMachineContext,
  event: SetSelectedTaskEvent,
) => iterationsToSelect(context, event).length > 0;
