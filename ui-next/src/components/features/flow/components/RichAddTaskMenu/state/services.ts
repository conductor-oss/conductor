import { queryClient } from "queryClient";
import { fetchWithContext, fetchContextNonHook } from "plugins/fetch";
import { logger } from "utils/logger";

import { featureFlags, FEATURES } from "utils/flags";
import { RichAddTaskMenuMachineContext } from "./types";

const fetchContext = fetchContextNonHook();

const taskVisibility = featureFlags.getValue(FEATURES.TASK_VISIBILITY, "READ");

export const fetchForTaskDefinitions = async ({
  authHeaders: headers,
}: RichAddTaskMenuMachineContext) => {
  const taskDefinitionsUrl = `/metadata/taskdefs?access=${taskVisibility}`;

  logger.info("Will search for task definitions", taskDefinitionsUrl);
  try {
    const response = await queryClient.fetchQuery(
      [fetchContext.stack, taskDefinitionsUrl],
      () => fetchWithContext(taskDefinitionsUrl, fetchContext, { headers }),
    );
    return response;
  } catch (error) {
    logger.error("Fetching task list page", error);
    return Promise.reject({ message: "Error fetching task list page" });
  }
};

export const fetchForWorkflowDefinitions = async ({
  authHeaders: headers,
}: RichAddTaskMenuMachineContext) => {
  const workflowDefinitionUrl = `/metadata/workflow?short=true`;

  logger.info("Will search for workflow definitions", workflowDefinitionUrl);
  try {
    const response = await queryClient.fetchQuery(
      [fetchContext.stack, workflowDefinitionUrl],
      () => fetchWithContext(workflowDefinitionUrl, fetchContext, { headers }),
    );
    return response;
  } catch (error) {
    logger.error("Fetching task list page", error);
    return Promise.reject({ message: "Error fetching task list page" });
  }
};
