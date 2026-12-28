import { ReactElement } from "react";
import { NodeData, PortData } from "reaflow";
import { AuthHeaders, FormTaskType, WorkflowDef } from "types";

export type TaskDefinition = {
  name: string;
  description: string;
};

export type OperationContextData = {
  id: string;
  port: PortData;
  node: NodeData;
};

export type BaseTaskMenuItem = {
  category: string;
  name: string;
  description: string;
  type: FormTaskType;
  version?: number;
  flagHidden?: boolean;
};

export type TaskMenuItem = BaseTaskMenuItem & {
  name: string;
  description: string;
  onClick: () => void;
  icon: ReactElement;
  category?: string;
  version?: number;
};

export enum RichAddMenuTabs {
  ALL_TAB = "ALL",
  SYSTEMS_TAB = "System",
  OPERATORS_TAB = "Operators",
  ALERTING_TAB = "Alerting",
  WORKERS_TAB = "Workers",
  AI_AGENTS_TAB = "AI Tasks",
  SUB_WORKFLOWS_TAB = "Sub Workflows",
}

/** A built-in tab, or the id of a tab a plugin registers. */
export type AddTaskMenuTab = RichAddMenuTabs | string;

export interface RichAddTaskMenuMachineContext {
  taskDefinitions: TaskDefinition[];
  workflowDefinitions: WorkflowDef[];
  workerMenuItems: BaseTaskMenuItem[];
  workflowMenuItems: BaseTaskMenuItem[];
  operationContext?: OperationContextData;
  authHeaders?: AuthHeaders;
  searchQuery: string;
  /** Search the user expanded from Quick Add; loads results without waiting. */
  expandedSearchQuery?: string;
  nodes: NodeData[];
  hoveredItem: string;
  selectedTab: AddTaskMenuTab;
  /** What a plugin tab is showing. */
  tabSelection?: unknown;
  isTaskDefFetched: boolean;
  isSubWfFetched: boolean;
  lastScrollTopPosition: number;
  toScrollTop: number;
  baseTaskMenuItems: BaseTaskMenuItem[];
  menuType: "quick" | "advanced";
}

export enum MainStates {
  INIT = "init",
  CLOSED = "closed",
  IDLE = "idle",
  FETCH_FOR_TASK_DEFINITIONS = "fetchForTaskDefinitions",
  FETCH_FOR_WORKFLOW_DEFINITIONS = "fetchForWorkflowDefinitions",
  WITH_TASK_DEFINITIONS = "withTaskDefinitions",
  WITH_WORKFLOW_DEFINITIONS = "withWorkflowDefinitions",
  SEARCH_FIELD = "searchField",
}

export enum RichAddTaskMenuEventTypes {
  TYPING = "TYPING",
  CLOSE_MENU = "CLOSE_MENU",
  GOT_TO_END = "GOT_TO_END",
  SET_HOVERED_ITEM = "SET_HOVERED_ITEM",
  SET_SELECTED_TAB = "SET_SELECTED_TAB",
  SCROLL_TO_TOP = "SCROLL_TO_TOP",
  SET_MENU_TYPE = "SET_MENU_TYPE",
  OPEN_TAB = "OPEN_TAB",
  SET_TAB_SELECTION = "SET_TAB_SELECTION",
}

export type TypingEvent = {
  type: RichAddTaskMenuEventTypes.TYPING;
  text: string;
};

export type CloseMenuEvent = {
  type: RichAddTaskMenuEventTypes.CLOSE_MENU;
};

export type GotToEndEvent = {
  type: RichAddTaskMenuEventTypes.GOT_TO_END;
  lastScrollTopPosition: number;
};
export type ScrollToTopEvent = {
  type: RichAddTaskMenuEventTypes.SCROLL_TO_TOP;
};

export type SetHoveredItemEvent = {
  type: RichAddTaskMenuEventTypes.SET_HOVERED_ITEM;
  data: string;
};

export type SetSelectedTabEvent = {
  type: RichAddTaskMenuEventTypes.SET_SELECTED_TAB;
  tab: AddTaskMenuTab;
};

export type SetMenuTypeEvent = {
  type: RichAddTaskMenuEventTypes.SET_MENU_TYPE;
  /** Load the full results for the current search right away. */
  expandSearch?: boolean;
  menuType: "quick" | "advanced";
};

/** Opens the side panel on a plugin tab, showing `selection`. */
export type OpenTabEvent = {
  type: RichAddTaskMenuEventTypes.OPEN_TAB;
  tab: string;
  selection: unknown;
};

export type SetTabSelectionEvent = {
  type: RichAddTaskMenuEventTypes.SET_TAB_SELECTION;
  selection: unknown;
};

export type RichAddTaskMenuEvents =
  | TypingEvent
  | CloseMenuEvent
  | GotToEndEvent
  | SetHoveredItemEvent
  | SetSelectedTabEvent
  | ScrollToTopEvent
  | SetMenuTypeEvent
  | OpenTabEvent
  | SetTabSelectionEvent;
