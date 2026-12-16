import LaunchIcon from "@mui/icons-material/Launch";
import { Box, Stack, Tooltip } from "@mui/material";
import { AutoRefreshButton, Button, Heading, LinearProgress } from "components";
import StatusBadge from "components/StatusBadge";
import TagChip from "components/ui/TagChip";
import { heldReason } from "./held";
import { useWaitingForWorker } from "./useWaitingForWorker";
import Agent from "components/features/agent/Agent";
import { AgentDisplayMode } from "components/features/agent/agent-types";
import {
  agentDisplayModeAtom,
  agentFirstUseAtom,
  executionAssistantBridge,
} from "components/features/agent/agentAtomsStore";
import { Flow } from "components/features/flow/Flow";
import OpenIcon from "components/icons/OpenIcon";
import ButtonLinks from "components/layout/header/ButtonLinks";
import { ConductorSectionHeader } from "components/layout/section/ConductorSectionHeader";
import { SidebarContext } from "components/providers/sidebar/context/SidebarContext";
import Error from "components/ui/Error";
import MuiAlert from "components/ui/MuiAlert";
import MuiTypography from "components/ui/MuiTypography";
import NavLink from "components/ui/NavLink";
import { SnackbarMessage } from "components/ui/SnackbarMessage";
import TwoPanesDivider from "components/ui/TwoPanesDivider";
import { CopyClipboardButton } from "components/ui/inputs/CopyClipboardButton";
import { useAtom } from "jotai";
import { WorkflowIntrospection } from "pages/execution/WorkflowIntrospection";
import React, { useCallback, useContext, useEffect, useMemo } from "react";
import { Helmet } from "react-helmet";
import { useLocation, useNavigate } from "react-router";
import { colors } from "theme/tokens/variables";
import {
  ExecutionTask,
  WorkflowExecution,
  WorkflowExecutionStatus,
} from "types/Execution";
import { TaskStatus } from "types/TaskStatus";
import {
  AGENT_DEFINITION_URL,
  AGENT_EXECUTIONS_URL,
  WORKFLOW_EXECUTION_URL,
} from "utils/constants/route";
import { openInNewTab } from "utils/helpers";
import { usePushHistory } from "utils/hooks/usePushHistory";
import { ActorRef } from "xstate";
import ActionModule from "./ActionModule";
import { AgentDefinitionView, AgentExecutionTab } from "./AgentExecution";
import InputOutput from "./ExecutionInputOutput";
import ExecutionJson from "./ExecutionJson";
import ExecutionSummary from "./ExecutionSummary";
import { isAgentWorkflowExecution } from "./helpers";
import LeftPanelTabs from "./LeftPanelTabs";
import { ReasonForIncompletion } from "./ReasonForIncompletion";
import RecordedValues from "./RecordedValues";
import { RightPanel } from "./RightPanel";
import { TaskList } from "./TaskList/TaskList";
import Timeline from "./Timeline";
import { FlowExecutionContextProvider } from "./state";
import { failedTaskOf } from "./state/failedTask";
import { useExecutionMachine } from "./state/hook";
import { CountdownEvents, ExecutionTabs } from "./state/types";

export const getExecutionBreadcrumbItems = ({
  pathname,
  executionId,
  workflowId,
}: {
  pathname: string;
  executionId?: string;
  workflowId?: string;
}) => {
  const isAgentExecutionRoute = pathname.startsWith(
    `${AGENT_EXECUTIONS_URL.BASE}/`,
  );

  return isAgentExecutionRoute
    ? [
        { label: "Agent Executions", to: AGENT_EXECUTIONS_URL.BASE },
        { label: executionId || "", to: "" },
      ]
    : [
        { label: "Workflow Executions", to: "/executions" },
        { label: workflowId || "", to: "" },
      ];
};

interface SecondaryActionsProps {
  execution: WorkflowExecution;
  countdownActor: ActorRef<CountdownEvents> | undefined;
  onRestartExecutionWithLatestDefinitions: () => void;
  onRestartExecutionWithCurrentDefinitions: () => void;
  onRetryExecutionFromFailed: () => void;
  onResumeExecution: () => void;
  onTerminateExecution: () => void;
  onPauseExecution: () => void;
  onRetryResumeSubworkflow: () => void;
  rerunExecutionWithLatestDefinitions: () => void;
  createSheduleWithLatestDefinitions: () => void;
  refetch: () => void;
}

const SecondaryActions = ({
  execution,
  countdownActor,
  onRestartExecutionWithLatestDefinitions,
  onRestartExecutionWithCurrentDefinitions,
  onRetryExecutionFromFailed,
  onResumeExecution,
  onTerminateExecution,
  onPauseExecution,
  onRetryResumeSubworkflow,
  rerunExecutionWithLatestDefinitions,
  createSheduleWithLatestDefinitions,
  refetch,
}: SecondaryActionsProps) => {
  const isDynamic = (
    execution?.input?._systemMetadata as Record<string, unknown>
  )?.dynamic;
  const isAgentExecution = isAgentWorkflowExecution(execution);
  const definitionName = execution.workflowType || execution.workflowName || "";
  return (
    execution && (
      <Box
        sx={{
          display: "flex",
          gap: 2,
          alignItems: "center",
        }}
      >
        {execution.parentWorkflowId && (
          <Button
            variant="text"
            size="small"
            onClick={() =>
              openInNewTab(`/execution/${execution.parentWorkflowId}`)
            }
            endIcon={<LaunchIcon />}
            sx={{ minWidth: "fit-content" }}
          >
            Parent Workflow
          </Button>
        )}

        <Box
          sx={{
            display: "flex",
            gap: 2,
            flexGrow: 0,
            flexShrink: 0,
          }}
        >
          {isDynamic ? null : (
            <Tooltip title="(CMD+Click) to open in a new tab" placement="top">
              <Button
                variant="text"
                size="small"
                startIcon={<OpenIcon />}
                sx={{ minWidth: "fit-content" }}
                component={NavLink as React.ElementType}
                path={
                  isAgentExecution
                    ? `${AGENT_DEFINITION_URL.BASE}/${encodeURIComponent(
                        definitionName,
                      )}/${execution.workflowVersion}`
                    : `/workflowDef/${encodeURIComponent(definitionName)}/${execution.workflowVersion}`
                }
              >
                View definition
              </Button>
            </Tooltip>
          )}
          <AutoRefreshButton
            buttonProps={{
              color: "secondary",
              size: "small",
              style: {
                fontSize: "9pt",
              },
            }}
            countdownActor={countdownActor!}
            execution={execution}
            refetch={refetch}
          />
          <ActionModule
            execution={execution}
            rerunExecutionWithLatestDefinitions={
              rerunExecutionWithLatestDefinitions
            }
            createSheduleWithLatestDefinitions={
              createSheduleWithLatestDefinitions
            }
            onRestartExecutionWithLatestDefinitions={
              onRestartExecutionWithLatestDefinitions
            }
            onRestartExecutionWithCurrentDefinitions={
              onRestartExecutionWithCurrentDefinitions
            }
            onRetryExecutionFromFailed={onRetryExecutionFromFailed}
            onResumeExecution={onResumeExecution}
            onTerminateExecution={onTerminateExecution}
            onPauseExecution={onPauseExecution}
            onRetryResumeSubworkflow={onRetryResumeSubworkflow}
          />
        </Box>
      </Box>
    )
  );
};

interface FailureAlertProps {
  failedWFLink: string;
  alertText: string;
}

const FailureAlert = ({ failedWFLink, alertText }: FailureAlertProps) => {
  const navigate = usePushHistory();

  const alertStyle = {
    padding: "0 10px",
    fontSize: "12px",
    height: "28px",
    width: "fit-content",
    fontWeight: "500",
    cursor: "pointer",
    marginRight: "10px",
    ".MuiAlert-message, .css-1ytlwq5-MuiAlert-icon": {
      padding: "4px 0px",
    },
    ".css-1ytlwq5-MuiAlert-icon": { marginRight: "8px" },
    "&:hover": {
      border: "1px solid #badfff",
    },
    alignItems: "center",
  };

  return (
    <MuiAlert
      style={alertStyle}
      variant="outlined"
      color="info"
      onClick={() => navigate(`/execution/${failedWFLink}`)}
    >
      {alertText}
    </MuiAlert>
  );
};

interface ExecutionAlertProps {
  execution: WorkflowExecution;
  openedTab: ExecutionTabs;
  failedTaskWithReason: ExecutionTask | undefined;
  handleJumpToTask: () => void;
}

const ExecutionAlert = ({
  execution,
  openedTab,
  failedTaskWithReason,
  handleJumpToTask,
}: ExecutionAlertProps) => {
  if (
    execution?.rateLimited ||
    (execution?.reasonForIncompletion &&
      execution?.status !== WorkflowExecutionStatus.COMPLETED &&
      // a held run is explained by its chip and summary
      !heldReason(execution))
  ) {
    return (
      <MuiAlert
        severity={execution?.rateLimited ? "warning" : "error"}
        sx={{
          ".MuiAlert-message": {
            display: "flex",
            justifyContent: "space-between",
            alignItems: "center",
            width: "100%",
            gap: 5,
          },
        }}
      >
        <Box>
          {execution?.rateLimited ? (
            "This execution is rate limited and will be executed once previous executions are completed."
          ) : (
            <ReasonForIncompletion reason={execution?.reasonForIncompletion} />
          )}
        </Box>

        {openedTab === ExecutionTabs.DIAGRAM_TAB && failedTaskWithReason && (
          <MuiTypography
            color="error"
            whiteSpace="nowrap"
            cursor="pointer"
            fontWeight={400}
            onClick={handleJumpToTask}
          >
            Jump to task
          </MuiTypography>
        )}
      </MuiAlert>
    );
  }
  return null;
};

export default function Execution() {
  const [
    {
      selectTask,
      expandDynamic,
      collapseDynamic,
      clearError,
      rerunExecutionWithLatestDefinitions,
      createSheduleWithLatestDefinitions,
      restartExecutionWithLatestDefinitions,
      restartExecutionWithCurrentDefinitions,
      retryExcutionFromFailed,
      retryResumeSubworkflow,
      resumeExecution,
      terminateExecution,
      pauseExecution,
      changeExecutionTab,
      closeRightPanel,
      refetch,
      handleUpdateVariables,
      selectNode,
    },
    {
      flowActor,
      execution,
      executionId,
      isReady,
      selectedTask,
      executionStatusMap,
      countdownActor,
      maybeError,
      maybeMessage,
      openedTab,
      taskListActor,
      rightPanelActor,
      isNoAccess,
      isNotFound,
      doWhileSelection,
      nodes,
    },
  ] = useExecutionMachine();
  const location = useLocation();
  const navigate = useNavigate();

  // Agent executions can be reached via a bookmarked/shared "/execution/:id"
  // link (or any other pre-existing entry point) rather than the Agents
  // section. Once we know the execution is agent-classified, swap the URL to
  // "/agentExecutions/:id" so the sidebar highlights "Executions" under
  // Agents instead of the plain Workflow item — without adding a back-button
  // stop. Only ever runs on the plain "/execution" route; already being on
  // "/agentExecutions/:id" is a no-op here.
  useEffect(() => {
    if (
      isAgentWorkflowExecution(execution) &&
      location.pathname.startsWith(`${WORKFLOW_EXECUTION_URL.BASE}/`)
    ) {
      navigate(
        location.pathname.replace(
          WORKFLOW_EXECUTION_URL.BASE,
          AGENT_EXECUTIONS_URL.BASE,
        ) + location.search,
        { replace: true },
      );
    }
  }, [execution, location.pathname, location.search, navigate]);

  executionAssistantBridge.closeRightPanel = closeRightPanel;
  executionAssistantBridge.isTaskPanelOpen = !!rightPanelActor;

  const clearExecutionAssistantBridgeOnUnmountRef = useCallback(
    (el: HTMLElement | null) => {
      if (el == null) {
        executionAssistantBridge.closeRightPanel = null;
        executionAssistantBridge.isTaskPanelOpen = false;
      }
    },
    [],
  );

  const { open: isSideBarOpen } = useContext(SidebarContext);

  const [, setAgentFirstUse] = useAtom(agentFirstUseAtom);
  const [agentDisplayMode, setAgentDisplayMode] = useAtom(agentDisplayModeAtom);

  // Task details and the assistant share the right pane. Prefer task details
  // whenever a task is selected (no useEffect — visibility is derived).
  const assistantVisiblyOpen =
    agentDisplayMode === AgentDisplayMode.FLOATING_EXPANDED &&
    rightPanelActor === undefined;

  const isFailure = (
    workflow: WorkflowExecution | undefined,
  ): string | undefined => {
    const workflowInput = workflow?.input;
    if (
      workflowInput?.reason &&
      workflowInput?.failureTaskId &&
      workflowInput?.workflowId &&
      workflowInput?.failureStatus
    ) {
      return workflowInput.workflowId as string;
    }
  };

  const isExecutionView = location.pathname.startsWith("/execution/");
  const waitingForWorker = useWaitingForWorker(execution);

  const failureWorkflowId = isFailure(execution);

  const leftPanelContent = (
    <>
      {execution && (
        <Box
          sx={{
            display: "flex",
            flexDirection: "column",
            overflow: "hidden",
            width: "100%",
            height: "100%",
            flexGrow: 1,
            position: "relative",
          }}
        >
          <>
            {openedTab === ExecutionTabs.AGENT_EXECUTION_TAB && execution && (
              <AgentExecutionTab execution={execution} />
            )}
            {openedTab === ExecutionTabs.DIAGRAM_TAB &&
              execution &&
              flowActor && (
                <FlowExecutionContextProvider
                  onExpandDynamic={expandDynamic}
                  onCollapseDynamic={collapseDynamic}
                  onSelectTask={selectTask}
                >
                  <Flow
                    flowActor={flowActor}
                    readOnly={true}
                    leftPanelExpanded={!!rightPanelActor}
                    isExecutionView={isExecutionView}
                  />
                </FlowExecutionContextProvider>
              )}
            {openedTab === ExecutionTabs.TASK_LIST_TAB && taskListActor && (
              <TaskList
                taskListActor={taskListActor}
                executionAlert={execution.reasonForIncompletion}
              />
            )}
            {openedTab === ExecutionTabs.TIMELINE_TAB && (
              <Timeline
                selectedTask={selectedTask}
                tasks={execution.tasks}
                executionStatusMap={executionStatusMap}
                onClick={selectTask}
              />
            )}
            {openedTab === ExecutionTabs.WORKFLOW_INTROSPECTION && (
              <WorkflowIntrospection
                workflow={execution}
                selectTask={selectTask}
              />
            )}
            {openedTab === ExecutionTabs.SUMMARY_TAB &&
              (isAgentWorkflowExecution(execution) ? (
                // Relabeled "Agent Definition" in LeftPanelTabs for agent
                // executions — a graph of the agent's static structure
                // (model/sub-agents/tools/guardrails), matching Conductor-Agents'
                // own UI, instead of the plain Conductor execution summary.
                <AgentDefinitionView execution={execution} />
              ) : (
                <ExecutionSummary execution={execution} />
              ))}
            {openedTab === ExecutionTabs.WORKFLOW_INPUT_OUTPUT_TAB && (
              <InputOutput
                execution={execution as unknown as Record<string, unknown>}
                data={[
                  {
                    title: "Input",
                    src: execution.input as Record<string, unknown>,
                    hidden: false,
                    style: {
                      minWidth: 400,
                    },
                  },
                  {
                    title: "Output",
                    src: execution.output,
                    hidden: false,
                    style: {
                      minWidth: 400,
                    },
                  },
                ]}
              />
            )}
            {openedTab === ExecutionTabs.JSON_TAB && (
              <ExecutionJson execution={execution} />
            )}
            {openedTab === ExecutionTabs.VARIABLES_TAB && (
              <InputOutput
                isEditable={
                  execution?.status === WorkflowExecutionStatus.RUNNING
                    ? true
                    : false
                }
                handleUpdate={handleUpdateVariables}
                execution={execution as unknown as Record<string, unknown>}
                data={[
                  {
                    title: "Variables",
                    src: execution.variables ?? {},
                    hidden: false,
                    style: {
                      minWidth: 340,
                    },
                  },
                ]}
              />
            )}
            {openedTab === ExecutionTabs.RECORDED_VALUES_TAB && (
              <RecordedValues execution={execution} selectTask={selectTask} />
            )}
            {openedTab === ExecutionTabs.TASKS_TO_DOMAIN_TAB && (
              <InputOutput
                execution={execution as unknown as Record<string, unknown>}
                data={[
                  {
                    title: "Task to Domain",
                    src: execution.taskToDomain ?? {},
                    hidden: !execution.taskToDomain,
                    style: {
                      minWidth: 340,
                    },
                  },
                ]}
              />
            )}
          </>
        </Box>
      )}
    </>
  );

  const rightPanelContent = (
    <>
      {assistantVisiblyOpen ? (
        <Box
          sx={{
            height: "100%",
            width: "100%",
            display: "flex",
            flex: "1 1 auto",
            overflowY: "scroll",
            flexDirection: "column",
            marginTop: 0,
            color: (theme) =>
              theme.palette?.mode === "dark" ? colors.gray14 : undefined,
            backgroundColor: (theme) =>
              theme.palette?.mode === "dark" ? colors.gray01 : undefined,
          }}
        >
          <Agent mode={AgentDisplayMode.TABBED} />
        </Box>
      ) : (
        rightPanelActor && (
          <Box
            sx={{
              height: "100%",
              width: "100%",
              display: "flex",
              flex: "1 1 auto",
              overflowY: "scroll",
              flexDirection: "column",
              marginTop: 0,
              color: (theme) =>
                theme.palette?.mode === "dark" ? colors.gray14 : undefined,
              backgroundColor: (theme) =>
                theme.palette?.mode === "dark" ? colors.gray01 : undefined,
            }}
          >
            <RightPanel
              rightPanelActor={rightPanelActor}
              workflowName={execution?.workflowName ?? ""}
              workflowStatus={execution?.status as string}
              doWhileSelection={doWhileSelection}
              workflowDefinition={execution?.workflowDefinition}
              execution={execution}
            />
          </Box>
        )
      )}
    </>
  );

  const workflowTitle = useMemo(
    () => execution?.workflowType || execution?.workflowName || null,
    [execution?.workflowType, execution?.workflowName],
  );

  const executionBreadcrumbItems = useMemo(
    () =>
      getExecutionBreadcrumbItems({
        pathname: location.pathname,
        executionId,
        workflowId: execution?.workflowId,
      }),
    [execution?.workflowId, executionId, location.pathname],
  );

  const failedTaskWithReason = useMemo(
    () => failedTaskOf(execution?.tasks, execution?.failedTaskId),
    [execution?.tasks, execution?.failedTaskId],
  );

  const handleJumpToTask = () => {
    const maybeSelectedNode = nodes?.find(
      (node) => node?.id === failedTaskWithReason?.referenceTaskName,
    );
    if (maybeSelectedNode) {
      selectNode(maybeSelectedNode);
    }
  };

  if (isNotFound) {
    const isAgentExecutionRoute = location.pathname.startsWith(
      `${AGENT_EXECUTIONS_URL.BASE}/`,
    );
    return (
      <Box
        sx={{
          height: "100%",
          width: "100%",
          display: "flex",
          flexDirection: "column",
          p: 5,
        }}
      >
        <Helmet>
          <title>Execution Not Found - {executionId}</title>
        </Helmet>
        <MuiTypography fontSize={20} fontWeight={700} mb={8}>
          ERROR
        </MuiTypography>
        <Error
          title="404"
          description="We're sorry but we couldn't locate that execution."
          buttonText="BACK TO EXECUTIONS"
          onClick={() =>
            navigate(
              isAgentExecutionRoute ? AGENT_EXECUTIONS_URL.BASE : "/executions",
            )
          }
        />
      </Box>
    );
  }

  return (
    <Box
      ref={clearExecutionAssistantBridgeOnUnmountRef}
      sx={{
        height: "100%",
        width: "100%",
      }}
    >
      <Helmet>
        <title>
          Execution - {workflowTitle === null ? "" : workflowTitle} -{" "}
          {executionId}
        </title>
      </Helmet>
      <SnackbarMessage
        message={maybeError?.text ?? ""}
        severity={
          (maybeError?.severity ?? "info") as
            | "info"
            | "success"
            | "warning"
            | "error"
        }
        onDismiss={clearError}
      />
      <SnackbarMessage
        message={maybeMessage?.text ?? ""}
        severity={
          (maybeMessage?.severity ?? "info") as
            | "info"
            | "success"
            | "warning"
            | "error"
        }
        onDismiss={clearError}
      />
      <Box
        id="workflow-execution-detail-container"
        sx={{
          height: "100%",
          flex: "1 1 0%",
          position: "relative",
          display: "flex",
          flexDirection: "column",
        }}
      >
        {!isReady && !isNoAccess && <LinearProgress />}

        {execution && (
          <Box>
            <ConductorSectionHeader
              id="workflow-execution-header-section"
              sx={{ minHeight: "65px" }}
              title={
                <Stack
                  flexDirection="row"
                  alignItems="center"
                  flexGrow={1}
                  minWidth={0}
                  gap={1}
                >
                  <Tooltip title={workflowTitle} arrow>
                    <Box
                      sx={{
                        overflow: "hidden",
                      }}
                    >
                      <Heading
                        fontWeight={500}
                        fontSize={"14pt"}
                        level={1}
                        sx={{
                          textOverflow: "ellipsis",
                          overflow: "hidden",
                          whiteSpace: "nowrap",
                          textTransform: "none",
                          letterSpacing: "normal",
                        }}
                      >
                        {workflowTitle}
                      </Heading>
                    </Box>
                  </Tooltip>
                  <CopyClipboardButton text={workflowTitle ?? ""} />
                  <StatusBadge
                    status={execution?.status as unknown as TaskStatus}
                  />
                  {heldReason(execution) ? (
                    <Tooltip title={heldReason(execution)}>
                      <TagChip
                        style={{ backgroundColor: "#F5BF42" }}
                        label="Waiting for compatible code"
                        id="held-chip"
                      />
                    </Tooltip>
                  ) : null}
                  {waitingForWorker ? (
                    <Tooltip title={waitingForWorker}>
                      <TagChip
                        style={{ backgroundColor: "#F5BF42" }}
                        label="Waiting for a worker"
                        id="waiting-for-worker-chip"
                      />
                    </Tooltip>
                  ) : null}
                  {execution.codePreview ? (
                    <Tooltip title="The code has not run yet: the diagram previews what it calls, read from the registered definition">
                      <TagChip label="Preview" id="code-preview-chip" />
                    </Tooltip>
                  ) : null}
                </Stack>
              }
              breadcrumbItems={executionBreadcrumbItems.map((item, index) =>
                index === executionBreadcrumbItems.length - 1
                  ? {
                      ...item,
                      icon: <CopyClipboardButton text={item.label} />,
                    }
                  : item,
              )}
              buttonsComponent={
                <Stack
                  flexDirection="row"
                  alignItems="center"
                  justifyContent={["start", "end", "end"]}
                  gap={2}
                  rowGap={2}
                  flexWrap="wrap"
                >
                  {failureWorkflowId && (
                    <FailureAlert
                      failedWFLink={failureWorkflowId}
                      alertText="Triggered by workflow failure"
                    />
                  )}

                  {!!execution?.output?.["conductor.failure_workflow"] && (
                    <FailureAlert
                      failedWFLink={
                        execution.output["conductor.failure_workflow"] as string
                      }
                      alertText="Triggered failure workflow"
                    />
                  )}

                  <ButtonLinks
                    isSideBarOpen={isSideBarOpen}
                    sx={{ gridArea: "links" }}
                    showDropdownOnly={true}
                  />

                  <SecondaryActions
                    execution={execution}
                    countdownActor={countdownActor}
                    rerunExecutionWithLatestDefinitions={
                      rerunExecutionWithLatestDefinitions
                    }
                    createSheduleWithLatestDefinitions={
                      createSheduleWithLatestDefinitions
                    }
                    onRestartExecutionWithLatestDefinitions={
                      restartExecutionWithLatestDefinitions
                    }
                    onRestartExecutionWithCurrentDefinitions={
                      restartExecutionWithCurrentDefinitions
                    }
                    onRetryExecutionFromFailed={retryExcutionFromFailed}
                    onResumeExecution={resumeExecution}
                    onTerminateExecution={terminateExecution}
                    onPauseExecution={pauseExecution}
                    onRetryResumeSubworkflow={retryResumeSubworkflow}
                    refetch={refetch}
                  />
                </Stack>
              }
            />

            <Box
              sx={{
                backgroundColor: "white",
                borderBottom: "1px solid rgba(0,0,0,.25)",
              }}
            >
              <ExecutionAlert
                execution={execution}
                openedTab={openedTab}
                failedTaskWithReason={failedTaskWithReason}
                handleJumpToTask={handleJumpToTask}
              />
              <LeftPanelTabs
                execution={execution}
                openedTab={openedTab}
                onChangeExecutionTab={changeExecutionTab}
                isAssistantOpen={assistantVisiblyOpen}
                onToggleAssistant={() => {
                  setAgentFirstUse(true);
                  if (assistantVisiblyOpen) {
                    setAgentDisplayMode(AgentDisplayMode.CLOSED);
                  } else {
                    if (rightPanelActor) {
                      closeRightPanel();
                    }
                    setAgentDisplayMode(AgentDisplayMode.FLOATING_EXPANDED);
                  }
                }}
              />
            </Box>
          </Box>
        )}

        <Box
          sx={{
            width: "100%",
            overflow: "visible",
            display: "flex",
            flexDirection: "column",
            backgroundColor: "transparent",
            fontSize: "13px",
            position: "relative",
            zIndex: 1,
            flexGrow: 1,
          }}
        >
          <Box
            sx={{
              display: "flex",
              height: "100%",
              position: "absolute",
              overflow: "visible",
              userSelect: "text",
              flexDirection: "row",
              left: "0px",
              right: "0px",
            }}
          >
            <TwoPanesDivider
              leftPanelContent={leftPanelContent}
              rightPanelContent={rightPanelContent}
              leftPanelExpanded={
                !assistantVisiblyOpen && rightPanelActor === undefined
              }
              setLeftPanelExpanded={closeRightPanel}
              hideCollapseButton={true}
            />
          </Box>
        </Box>
      </Box>
    </Box>
  );
}
