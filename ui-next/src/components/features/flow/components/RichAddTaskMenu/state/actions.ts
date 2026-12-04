import { WorkflowDef } from "types/WorkflowDef";
import { assign, DoneInvokeEvent, raise } from "xstate";
import {
  RichAddTaskMenuMachineContext,
  TypingEvent,
  TaskDefinition,
  SetHoveredItemEvent,
  SetSelectedTabEvent,
  RichAddMenuTabs,
  GotToEndEvent,
  BaseTaskMenuItem,
  RichAddTaskMenuEventTypes,
  ScrollToTopEvent,
  SetMenuTypeEvent,
  OpenTabEvent,
  SetTabSelectionEvent,
} from "./types";
import { TaskType } from "types/common";
import _first from "lodash/first";
import { itemFilterMatcher } from "../helpers";
import { uniqueTaskIdGenerator } from "../taskGenerator";
import { getALL_TASKS } from "../supportedTasks";

export const persistSearchQuery = assign<
  RichAddTaskMenuMachineContext,
  TypingEvent
>({
  searchQuery: (context, event) => event.text,
});

export const clearSearchQuery = assign<RichAddTaskMenuMachineContext>({
  searchQuery: "",
});

export const persistTaskDefinitions = assign<
  RichAddTaskMenuMachineContext,
  DoneInvokeEvent<TaskDefinition[]>
>((_context, event) => {
  // A server may register task definitions for its own system tasks (e.g. a
  // definition named BUSINESS_RULE). Those already have a dedicated menu entry,
  // so don't also list them as remote workers.
  const menuTaskTypes = new Set<string>(
    getALL_TASKS().map((item) => item.type),
  );
  return {
    taskDefinitions: event.data,
    workerMenuItems: event.data
      .filter((task) => !menuTaskTypes.has(task.name))
      .map(
        (task): BaseTaskMenuItem => ({
          category: RichAddMenuTabs.WORKERS_TAB,
          name: task.name,
          description: task.description,
          type: TaskType.SIMPLE,
        }),
      ),
    isTaskDefFetched: true, // FIXME, remove flags.
  };
});

export const persistWorkflowDefinitions = assign<
  RichAddTaskMenuMachineContext,
  DoneInvokeEvent<WorkflowDef[]>
>((_context, event) => {
  return {
    workflowDefinitions: event.data,
    workflowMenuItems: event.data.map(
      (workflow): BaseTaskMenuItem => ({
        category: RichAddMenuTabs.SUB_WORKFLOWS_TAB,
        name: workflow.name,
        description: workflow.description,
        version: workflow.version,
        type: TaskType.SUB_WORKFLOW,
      }),
    ),
    isSubWfFetched: true,
  };
});

export const persistHoveredItem = assign<
  RichAddTaskMenuMachineContext,
  SetHoveredItemEvent
>({
  hoveredItem: (context, event) => event.data,
});

export const persistSelectedTab = assign<
  RichAddTaskMenuMachineContext,
  SetSelectedTabEvent
>({
  selectedTab: (context, event) => event.tab,
});

export const setSelectedTabAll = assign<RichAddTaskMenuMachineContext>({
  selectedTab: RichAddMenuTabs.ALL_TAB,
});

export const persistLastScrollPosition = assign<
  RichAddTaskMenuMachineContext,
  GotToEndEvent
>({
  lastScrollTopPosition: (context, event) => event.lastScrollTopPosition,
});

export const updateToScrollTop = assign<RichAddTaskMenuMachineContext>({
  toScrollTop: (context) => context.lastScrollTopPosition,
});

export const persistToScrollTop = assign<RichAddTaskMenuMachineContext>({
  toScrollTop: () => 0,
  lastScrollTopPosition: () => 0,
});

export const resetToScrollTop = raise<
  RichAddTaskMenuMachineContext,
  ScrollToTopEvent
>(
  (__, _event) => ({
    type: RichAddTaskMenuEventTypes.SCROLL_TO_TOP,
  }),
  { delay: 100 },
);

export const preSelectTheFirstItem = assign<
  RichAddTaskMenuMachineContext,
  SetSelectedTabEvent
>({
  hoveredItem: (context) => {
    const allItems = context.baseTaskMenuItems
      .concat(context?.workerMenuItems ?? [])
      .concat(context?.workflowMenuItems);

    const finder = itemFilterMatcher(context.searchQuery, context.selectedTab);

    const firstItem = allItems.find(finder);

    return firstItem ? uniqueTaskIdGenerator(firstItem) : context.hoveredItem;
  },
});
export const hoverFirstItem = assign<RichAddTaskMenuMachineContext>({
  hoveredItem: (context) => {
    const firstAllTasks = _first(context.baseTaskMenuItems);
    return firstAllTasks
      ? uniqueTaskIdGenerator(firstAllTasks)
      : context.hoveredItem;
  },
});

export const persistMenuType = assign<
  RichAddTaskMenuMachineContext,
  SetMenuTypeEvent
>({
  menuType: (context, event) => event.menuType,
  expandedSearchQuery: (context, event) =>
    event.expandSearch ? context.searchQuery : undefined,
});

export const persistTabSelection = assign<
  RichAddTaskMenuMachineContext,
  OpenTabEvent | SetTabSelectionEvent
>((_context, event) => ({ tabSelection: event.selection }));

export const switchToAdvancedMenu = raise<
  RichAddTaskMenuMachineContext,
  SetMenuTypeEvent
>({
  type: RichAddTaskMenuEventTypes.SET_MENU_TYPE,
  menuType: "advanced",
});

export const selectOpenedTab = raise<
  RichAddTaskMenuMachineContext,
  OpenTabEvent,
  SetSelectedTabEvent
>((_context, event) => ({
  type: RichAddTaskMenuEventTypes.SET_SELECTED_TAB,
  tab: event.tab,
}));
