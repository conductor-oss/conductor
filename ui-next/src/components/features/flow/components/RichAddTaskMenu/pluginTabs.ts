import { ReactElement, useMemo } from "react";
import { pluginRegistry } from "plugins/registry";
import { AddTaskMenuTabRegistration } from "plugins/registry/types";
import { ActorRef } from "xstate";
import {
  RichAddTaskMenuEvents,
  RichAddTaskMenuEventTypes,
} from "./state/types";

/** A plugin tab entry, shaped like the other Add Task menu items. */
export type PluginTabMenuItem = {
  /** Unique across all plugin tabs. */
  pluginKey: string;
  category: string;
  name: string;
  description: string;
  searchTerms?: string[];
  icon: ReactElement<any>;
  onClick: () => void;
};

export type PluginTabSection = {
  tab: AddTaskMenuTabRegistration;
  items: PluginTabMenuItem[];
};

/**
 * Entries of every plugin tab in the Add Task menus. Picking one opens the
 * side panel on its tab, showing the entry's selection.
 */
export const usePluginTabSections = (
  richAddTaskMenuActor: ActorRef<RichAddTaskMenuEvents>,
): PluginTabSection[] => {
  const tabs = pluginRegistry.getAddTaskMenuTabs();
  // Plugins register before the app renders, so the same hooks run in the
  // same order on every render.
  // eslint-disable-next-line react-hooks/rules-of-hooks
  const itemsPerTab = tabs.map((tab) => tab.useItems());
  return useMemo(
    () =>
      tabs.map((tab, index) => ({
        tab,
        items: itemsPerTab[index].map((item) => ({
          pluginKey: `${tab.id}-${item.key}`,
          category: tab.id,
          name: item.name,
          description: item.description ?? "",
          searchTerms: item.searchTerms,
          icon: item.icon,
          onClick: () =>
            richAddTaskMenuActor.send({
              type: RichAddTaskMenuEventTypes.OPEN_TAB,
              tab: tab.id,
              selection: item.selection,
            }),
        })),
      })),
    // Each tab's items are memoized by its hook; the array around them is not.
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [richAddTaskMenuActor, ...itemsPerTab],
  );
};
