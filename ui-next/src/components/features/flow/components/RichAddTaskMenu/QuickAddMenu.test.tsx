import { fireEvent, render, screen } from "@testing-library/react";
import { vi } from "vitest";
import { createMachine, interpret } from "xstate";
import { pluginRegistry } from "plugins/registry";
import {
  AddTaskMenuTabContentProps,
  AddTaskMenuTabItem,
  AddTaskMenuTabRegistration,
} from "plugins/registry/types";
import { WorkflowEditContext } from "pages/definition/state";
import { WorkflowDefinitionEvents } from "pages/definition/state/types";
import { TaskType } from "types";
import AddTaskSidebar from "./AddTaskSidebar";
import QuickAddMenu from "./QuickAddMenu";
import { RichAddMenuTabs, RichAddTaskMenuEventTypes } from "./state/types";
import { richAddTaskMenuMachine } from "./state/machine";

function registerTab(entries: { name: string; term?: string }[]) {
  const items: AddTaskMenuTabItem[] = entries.map(({ name, term }) => ({
    key: name,
    name,
    searchTerms: term ? [term] : undefined,
    icon: <span />,
    selection: { entry: name },
  }));
  const Content = ({
    selection,
    setSelection,
    addTask,
    searchQuery,
  }: AddTaskMenuTabContentProps) => (
    <div>
      <p>Showing {JSON.stringify(selection ?? null)}</p>
      <p>Filter {searchQuery}</p>
      <button onClick={() => setSelection({ entry: "picked" })}>Pick</button>
      <button
        onClick={() =>
          addTask({
            name: "s3_get_object_v2",
            taskReferenceName: "s3_get_object_v2_ref",
            type: TaskType.SIMPLE,
          })
        }
      >
        Add plugin task
      </button>
    </div>
  );
  const tab: AddTaskMenuTabRegistration = {
    id: "Apps",
    label: "Apps",
    icon: () => null,
    quickAddTitle: "Plugin apps",
    useItems: () => items,
    content: Content,
  };
  vi.spyOn(pluginRegistry, "getAddTaskMenuTabs").mockReturnValue([tab]);
}

function renderMenu(menu: typeof richAddTaskMenuMachine) {
  const parent = interpret(
    createMachine<object, WorkflowDefinitionEvents>({
      predictableActionArguments: true,
      invoke: { id: "menu", src: menu },
    }),
  ).start();
  const send = vi.spyOn(parent, "send");
  const actor = parent.state.children.menu;
  const anchor = document.body.appendChild(document.createElement("button"));
  const { rerender, unmount } = render(
    <QuickAddMenu anchorEl={anchor} richAddTaskMenuActor={actor} />,
    {
      wrapper: ({ children }) => (
        <WorkflowEditContext.Provider
          value={{ workflowDefinitionActor: parent }}
        >
          {children}
        </WorkflowEditContext.Provider>
      ),
    },
  );
  return {
    actor,
    send,
    rerender,
    cleanup: () => {
      unmount();
      anchor.remove();
      parent.stop();
      vi.restoreAllMocks();
    },
  };
}

it("shows no plugin tab without a plugin", () => {
  const { actor, rerender, cleanup } = renderMenu(richAddTaskMenuMachine);
  try {
    expect(screen.queryByText("Connected Apps")).toBeNull();
    actor.send({
      type: RichAddTaskMenuEventTypes.SET_MENU_TYPE,
      menuType: "advanced",
    });
    rerender(<AddTaskSidebar open richAddTaskMenuActor={actor} />);
    expect(screen.getByText("Worker Tasks")).toBeVisible();
    expect(screen.queryByText("Connected Apps")).toBeNull();
  } finally {
    cleanup();
  }
});

it("finds a plugin entry by name or search term and adds tasks from its tab", async () => {
  registerTab([
    { name: "Cloud Storage", term: "object-store" },
    { name: "Cloud Catalog" },
  ]);
  const workerName = "S3.Sync-Worker";
  const menu = richAddTaskMenuMachine.withContext({
    ...richAddTaskMenuMachine.context,
    workerMenuItems: [
      workerName,
      "Search Catalog",
      "Catalog",
      "Archive Catalog",
      "List Catalog",
    ].map((name) => ({
      name,
      description: "",
      type: TaskType.SIMPLE,
      category: RichAddMenuTabs.WORKERS_TAB,
    })),
    operationContext: {
      id: "end",
      node: { id: "end", data: { task: { type: TaskType.TERMINAL } } },
      port: { id: "end-port", side: "NORTH", width: 1, height: 1 },
    },
    nodes: [
      {
        id: "existing",
        data: { task: { taskReferenceName: "s3_get_object_v2_ref" } },
      },
    ],
  });
  const { actor, send, rerender, cleanup } = renderMenu(menu);
  try {
    expect(screen.getByText("Plugin apps")).toBeInTheDocument();
    expect(screen.getAllByText("Cloud Storage")).toHaveLength(1);
    const search = screen.getByPlaceholderText("Search tasks...");
    fireEvent.change(search, { target: { value: "CATALOG" } });
    expect(
      screen.getAllByText(/catalog/i).map((item) => item.textContent),
    ).toEqual([
      "Search Catalog",
      "Catalog",
      "Archive Catalog",
      "Cloud Catalog",
    ]);
    fireEvent.change(search, { target: { value: workerName } });
    fireEvent.click(screen.getByText(workerName));
    expect(send).toHaveBeenLastCalledWith(
      expect.objectContaining({
        operation: {
          payload: {
            name: workerName,
            taskReferenceName: `${workerName}_ref`,
            type: TaskType.SIMPLE,
          },
        },
      }),
    );
    fireEvent.change(search, { target: { value: "List Objects" } });
    expect(screen.queryByText("Cloud Storage")).toBeNull();
    for (const value of ["cloud storage", "object-store"]) {
      fireEvent.change(search, { target: { value } });
      expect(screen.getAllByText("Cloud Storage")).toHaveLength(1);
    }
    fireEvent.click(screen.getByText("Cloud Storage"));
    expect(actor.getSnapshot().context).toMatchObject({
      menuType: "advanced",
      selectedTab: "Apps",
      searchQuery: "",
      tabSelection: { entry: "Cloud Storage" },
    });
    rerender(<AddTaskSidebar open richAddTaskMenuActor={actor} />);
    expect(screen.getByText('Showing {"entry":"Cloud Storage"}')).toBeVisible();
    fireEvent.change(screen.getByPlaceholderText("Search tasks..."), {
      target: { value: "get" },
    });
    expect(screen.getByText("Filter get")).toBeVisible();
    fireEvent.click(screen.getByText("Pick"));
    expect(screen.getByText('Showing {"entry":"picked"}')).toBeVisible();
    fireEvent.click(screen.getByText("Add plugin task"));
    expect(send).toHaveBeenLastCalledWith(
      expect.objectContaining({
        operation: {
          payload: {
            name: "s3_get_object_v2",
            taskReferenceName: "s3_get_object_v2_ref_1",
            type: TaskType.SIMPLE,
          },
        },
      }),
    );
    fireEvent.click(screen.getByText("All"));
    expect(actor.getSnapshot().context.tabSelection).toBeUndefined();
    fireEvent.click(screen.getByText("Apps"));
    expect(screen.getByText("Showing null")).toBeVisible();
  } finally {
    cleanup();
  }
});

it("shows every plugin entry and previews the first eight search matches in list order", async () => {
  const entries = Array.from({ length: 14 }, (_, i) => ({
    name: `App ${String(i + 1).padStart(2, "0")}`,
    term: `integration-${i}`,
  }));
  registerTab(entries);
  const workers = [
    "App",
    "App 00",
    "Aardvark App",
    "App Archive",
    "App Worker",
  ];
  const menu = richAddTaskMenuMachine.withConfig(
    {
      services: {
        fetchForTaskDefinitions: async () => workers.map((name) => ({ name })),
      },
    },
    {
      ...richAddTaskMenuMachine.context,
      workerMenuItems: workers.map((name) => ({
        name,
        type: TaskType.SIMPLE,
        category: RichAddMenuTabs.WORKERS_TAB,
        description: "",
      })),
    },
  );
  const { actor, rerender, cleanup } = renderMenu(menu);
  try {
    for (const entry of entries) {
      expect(screen.getByText(entry.name)).toBeVisible();
    }
    const search = screen.getByPlaceholderText("Search tasks...");
    fireEvent.change(search, { target: { value: "simple" } });
    expect(screen.getByText("Worker Task (Simple)")).toBeVisible();
    expect(screen.getByText(workers[0])).toBeVisible();
    expect(screen.getByText(workers[1])).toBeVisible();
    expect(screen.queryByText(workers[2])).not.toBeInTheDocument();
    expect(screen.getByText("+3 more")).toBeVisible();
    fireEvent.change(search, { target: { value: "Javascript" } });
    expect(screen.getByText("Javascript")).toBeVisible();
    fireEvent.change(search, { target: { value: "App" } });
    expect(
      screen.getAllByRole("option").map((e) => e.getAttribute("aria-label")),
    ).toEqual([
      "App",
      "App 00",
      "Aardvark App",
      "App 01",
      "App 02",
      "App 03",
      "App 04",
      "App 05",
    ]);
    expect(screen.getByRole("button", { name: /see all/i })).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: /see all/i }));
    expect(actor.getSnapshot().context).toMatchObject({
      menuType: "advanced",
      searchQuery: "App",
    });
    rerender(<AddTaskSidebar open richAddTaskMenuActor={actor} />);
    expect(screen.getByPlaceholderText("Search tasks...")).toHaveValue("App");
    expect(
      await screen.findByText("Aardvark App", {}, { timeout: 2500 }),
    ).toBeVisible();
    expect(screen.getByText("App 14")).toBeVisible();
    const advancedSearch = screen.getByPlaceholderText("Search tasks...");
    fireEvent.change(advancedSearch, { target: { value: "integration-13" } });
    expect(screen.getByText("App 14")).toBeVisible();
    fireEvent.change(advancedSearch, { target: { value: "Javascript" } });
    expect(screen.queryByText("Inline Task")).not.toBeInTheDocument();
    fireEvent.change(advancedSearch, { target: { value: "Inline Task" } });
    expect(screen.getByText("Inline Task")).toBeVisible();
  } finally {
    cleanup();
  }
});
