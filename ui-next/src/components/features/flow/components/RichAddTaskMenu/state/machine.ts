import { createMachine, sendParent } from "xstate";
import {
  RichAddTaskMenuMachineContext,
  MainStates,
  RichAddTaskMenuEventTypes,
  RichAddTaskMenuEvents,
  RichAddMenuTabs,
} from "./types";
import * as actions from "./actions";
import * as services from "./services";
import * as guards from "./guards";

const MINIMUM_CHARS_TO_SEARCH = 3;

// Expanding a search from Quick Add loads results even for a one-character query.
const isExpandedSearch = (context: RichAddTaskMenuMachineContext) =>
  context.menuType === "advanced" &&
  context.expandedSearchQuery === context.searchQuery;

export const richAddTaskMenuMachine = createMachine<
  RichAddTaskMenuMachineContext,
  RichAddTaskMenuEvents
>(
  {
    id: "richAddTaskMenuMachine",
    initial: "init",
    predictableActionArguments: true,
    context: {
      taskDefinitions: [],
      workflowDefinitions: [],
      authHeaders: undefined,
      operationContext: undefined,
      searchQuery: "",
      nodes: [],
      hoveredItem: "",
      selectedTab: RichAddMenuTabs.ALL_TAB,
      isSubWfFetched: false,
      isTaskDefFetched: false,
      lastScrollTopPosition: 0,
      toScrollTop: 0,
      baseTaskMenuItems: [],
      workerMenuItems: [],
      workflowMenuItems: [],
      menuType: "quick",
    },

    states: {
      init: {
        type: "parallel",
        states: {
          main: {
            initial: MainStates.INIT,
            on: {
              [RichAddTaskMenuEventTypes.CLOSE_MENU]: {
                actions: ["setSelectedTabAll"],
                target: `#richAddTaskMenuMachine.init.main.${MainStates.CLOSED}`,
              },
              [RichAddTaskMenuEventTypes.SET_HOVERED_ITEM]: {
                actions: ["persistHoveredItem"],
              },
              [RichAddTaskMenuEventTypes.SET_SELECTED_TAB]: [
                {
                  cond: (context, event) =>
                    guards.isTabIsWorkers(context, event) &&
                    guards.isTaskDefNotFetched(context),
                  actions: ["persistSelectedTab"],
                  target: `#richAddTaskMenuMachine.init.main.${MainStates.FETCH_FOR_TASK_DEFINITIONS}`,
                },
                {
                  actions: [
                    "persistSelectedTab",
                    "preSelectTheFirstItem",
                    "persistToScrollTop",
                  ],
                },
              ],
              [RichAddTaskMenuEventTypes.SET_MENU_TYPE]: [
                {
                  cond: (_, event) => event.menuType === "advanced",
                  actions: ["persistMenuType", sendParent((_, event) => event)],
                },
                {
                  actions: ["persistMenuType"],
                },
              ],
              [RichAddTaskMenuEventTypes.OPEN_TAB]: {
                actions: [
                  "clearSearchQuery",
                  "persistTabSelection",
                  "switchToAdvancedMenu",
                  "selectOpenedTab",
                ],
              },
              [RichAddTaskMenuEventTypes.SET_TAB_SELECTION]: {
                actions: ["persistTabSelection"],
              },
            },
            states: {
              [MainStates.INIT]: {
                entry: "hoverFirstItem",
                always: {
                  target: MainStates.IDLE,
                },
              },
              [MainStates.CLOSED]: {
                always: {
                  target: "#richAddTaskMenuMachine.final",
                },
              },
              [MainStates.IDLE]: {
                always: {
                  cond: isExpandedSearch,
                  target: MainStates.FETCH_FOR_TASK_DEFINITIONS,
                },
                after: {
                  500: {
                    target: MainStates.FETCH_FOR_TASK_DEFINITIONS,
                    cond: (context) => {
                      const result =
                        context.searchQuery.length > MINIMUM_CHARS_TO_SEARCH;
                      return result;
                    },
                  },
                },
                on: {
                  [RichAddTaskMenuEventTypes.TYPING]: {
                    target: MainStates.IDLE,
                    actions: "preSelectTheFirstItem",
                  },
                  [RichAddTaskMenuEventTypes.GOT_TO_END]: {
                    actions: "persistLastScrollPosition",
                    target: "fetchForTaskDefinitions",
                  },
                },
              },
              [MainStates.FETCH_FOR_TASK_DEFINITIONS]: {
                invoke: {
                  id: "fetchForTaskDefinitions",
                  src: "fetchForTaskDefinitions",
                  onDone: {
                    actions: "persistTaskDefinitions",
                    target: MainStates.WITH_TASK_DEFINITIONS,
                  },
                },
              },
              [MainStates.WITH_TASK_DEFINITIONS]: {
                entry: ["updateToScrollTop", "preSelectTheFirstItem"],
                on: {
                  [RichAddTaskMenuEventTypes.TYPING]: {
                    target: MainStates.WITH_TASK_DEFINITIONS,
                  },
                },
              },
              [MainStates.WITH_WORKFLOW_DEFINITIONS]: {
                entry: ["updateToScrollTop", "preSelectTheFirstItem"],
                on: {
                  [RichAddTaskMenuEventTypes.SET_SELECTED_TAB]: [
                    {
                      cond: (context, event) =>
                        guards.isTabIsWorkers(context, event) &&
                        guards.isTaskDefNotFetched(context),
                      target: MainStates.FETCH_FOR_TASK_DEFINITIONS,
                      actions: ["persistSelectedTab"],
                    },
                  ],
                },
              },
            },
          },
          [MainStates.SEARCH_FIELD]: {
            on: {
              [RichAddTaskMenuEventTypes.TYPING]: {
                actions: ["persistSearchQuery", "preSelectTheFirstItem"],
              },
            },
          },
        },
      },
      final: {
        type: "final",
      },
    },
  },
  {
    services,
    actions: actions as any,
    guards: guards as any,
  },
);
