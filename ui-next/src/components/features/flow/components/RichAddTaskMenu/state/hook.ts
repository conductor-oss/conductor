import { useSelector } from "@xstate/react";
import { ActorRef } from "xstate";

import {
  MainStates,
  RichAddTaskMenuEvents,
  RichAddTaskMenuEventTypes,
} from "./types";
import { NodeData } from "reaflow";

export const useRichAddTaskMenu = (
  richAddTaskMenuActor: ActorRef<RichAddTaskMenuEvents>,
) => {
  const menuType = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.menuType,
  );

  const tabSelection = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.tabSelection,
  );

  // Add scroll position tracking
  const scrollPosition = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.toScrollTop,
  );

  const operationContext = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.operationContext,
  );

  const nodes = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.nodes,
  ) as NodeData[];

  const workerMenuItems = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.workerMenuItems ?? [],
  );

  const subWorkflowMenuItems = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.workflowMenuItems ?? [],
  );

  const selectedTab = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.selectedTab,
  );

  const isFetching = useSelector(
    richAddTaskMenuActor,
    (state) =>
      state.matches(`init.main.${MainStates.FETCH_FOR_TASK_DEFINITIONS}`) ||
      state.matches(`init.main.${MainStates.FETCH_FOR_WORKFLOW_DEFINITIONS}`),
  );

  const searchQuery = useSelector(
    richAddTaskMenuActor,
    (state) => state.context.searchQuery,
  );

  const handleChangeMenuType = (
    menuType: "quick" | "advanced",
    expandSearch = false,
  ) => {
    richAddTaskMenuActor.send({
      type: RichAddTaskMenuEventTypes.SET_MENU_TYPE,
      menuType,
      expandSearch,
    });
  };

  const handleSetTabSelection = (selection: unknown) => {
    richAddTaskMenuActor.send({
      type: RichAddTaskMenuEventTypes.SET_TAB_SELECTION,
      selection,
    });
  };

  const handleTyping = (value: any) => {
    richAddTaskMenuActor.send({
      type: RichAddTaskMenuEventTypes.TYPING,
      text: value,
    });
  };

  return [
    {
      menuType,
      tabSelection,
      scrollPosition,
      operationContext,
      nodes,
      workerMenuItems,
      subWorkflowMenuItems,
      selectedTab,
      isFetching,
      searchQuery,
    },
    {
      handleChangeMenuType,
      handleSetTabSelection,
      handleTyping,
    },
  ] as const;
};
