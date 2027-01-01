import { Divider } from "@mui/material";
import PlayIcon from "components/icons/PlayIcon";
import SectionHeader from "components/layout/SectionHeader";
import SectionContainer from "components/ui/layout/SectionContainer";
import SectionHeaderActions from "components/ui/layout/SectionHeaderActions";
import { ReactNode } from "react";
import { Helmet } from "react-helmet";
import { RUN_WORKFLOW_URL } from "utils/constants/route";
import { featureFlags, FEATURES } from "utils/flags";
import { usePushHistory } from "utils/hooks/usePushHistory";
import ImportBpmnButton from "./SplitWorkflowDefinitionButton/ImportBpmnButton";
import SplitWorkflowDefinitionButton from "./SplitWorkflowDefinitionButton/SplitWorkflowDefinitionButton";
import ExecutionSearch from "./workflowSearchComponents/ExecutionSearch";

export interface WorkflowSearchProps {
  /** Classifier filter passed to /workflow/search ("workflow" | "agent"). */
  classifier?: string;
  /** When set, scopes results to a single agent and shows it in the title. */
  agentName?: string;
  /** Page and document title. */
  title?: string;
  /** Header actions; pass `null` to render none. Defaults to workflow actions. */
  headerActions?: ReactNode;
  /**
   * Label for the More filters toggle that excludes sub-executions (those with
   * a parentWorkflowId), e.g. "Exclude sub-agents".
   */
  excludeSubLabel?: string;
}

export default function WorkflowPanel({
  classifier = "workflow",
  agentName,
  title = "Workflow Executions",
  headerActions,
  excludeSubLabel,
}: WorkflowSearchProps = {}) {
  const pushHistory = usePushHistory();
  const isImportBpmnHidden = featureFlags.isEnabled(FEATURES.HIDE_IMPORT_BPMN);

  const defaultActions = (
    <SectionHeaderActions
      buttons={[
        ...(isImportBpmnHidden
          ? []
          : [
              { customButtonElement: <ImportBpmnButton /> },
              {
                customButtonElement: (
                  <Divider
                    orientation="vertical"
                    flexItem
                    sx={{
                      height: 24,
                      alignSelf: "center",
                      display: { xs: "none", sm: "block" },
                    }}
                  />
                ),
              },
            ]),
        {
          label: "Run workflow",
          color: "secondary",
          onClick: () => pushHistory(RUN_WORKFLOW_URL),
          startIcon: <PlayIcon />,
        },
        {
          customButtonElement: <SplitWorkflowDefinitionButton />,
        },
      ]}
    />
  );

  const pageTitle = agentName ? `${title}: ${agentName}` : title;

  return (
    <>
      <Helmet>
        <title>{title}</title>
      </Helmet>
      <SectionHeader
        _deprecate_marginTop={0}
        title={pageTitle}
        actions={headerActions !== undefined ? headerActions : defaultActions}
      />
      <SectionContainer>
        <ExecutionSearch
          classifier={classifier}
          agentName={agentName}
          excludeSubLabel={excludeSubLabel}
        />
      </SectionContainer>
    </>
  );
}
