import { fireEvent, render, screen } from "@testing-library/react";
import { vi } from "vitest";
import { createMachine, interpret } from "xstate";
import { pluginRegistry } from "plugins/registry";
import { useFetch } from "utils/query";
import { WorkflowEditContext } from "pages/definition/state";
import { WorkflowDefinitionEvents } from "pages/definition/state/types";
import { TaskType } from "types";
import AddTaskSidebar from "./AddTaskSidebar";
import QuickAddMenu from "./QuickAddMenu";
import { RichAddMenuTabs } from "./state/types";
import { richAddTaskMenuMachine } from "./state/machine";

vi.mock("utils/query", async (original) => ({
  ...(await original<typeof import("utils/query")>()),
  useFetch: vi.fn(),
}));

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

it("finds a provider by name or type and adds operations from its connection", async () => {
  vi.spyOn(pluginRegistry, "getNewIntegrationModal").mockReturnValue(
    () => null,
  );
  const provider = {
    name: "Cloud Storage",
    type: "object-store",
    enabled: true,
    category: "MCP",
  };
  vi.mocked(useFetch).mockReturnValue({
    data: [
      provider,
      { ...provider, name: "Cloud Catalog", type: "cloud-catalog" },
      { ...provider, name: "Inactive provider", enabled: false },
      { ...provider, name: "Broker", category: "MESSAGE_BROKER" },
    ],
  } as ReturnType<typeof useFetch>);
  const connection = { name: "My.S3-Connection", type: provider.type };
  const workerName = "S3.Sync-Worker";
  const operations = [
    ["List Functions", "list_functions", "list_functions_ref"],
    ["S3.Get/Object-v2", "s3_get_object_v2", "s3_get_object_v2_ref_1"],
    ["s3Upload", "s3_upload", "s3_upload_ref"],
    ["http_v2", "http_v2", "http_v2_ref"],
    ["!!!", "integration", "integration_ref"],
  ];
  const menu = richAddTaskMenuMachine.withConfig(
    {
      services: {
        fetchForMCPIntegrations: async () => ({
          supportedIntegrations: [provider],
          availableIntegrations: [connection],
        }),
        fetchForIntegrationTools: async () =>
          operations.map(([api]) => ({ api })),
      },
    },
    {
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
    },
  );
  const { actor, send, rerender, cleanup } = renderMenu(menu);
  try {
    expect(screen.getByText("Connected Apps")).toBeInTheDocument();
    expect(screen.getAllByText(provider.name)).toHaveLength(1);
    expect(screen.queryByText("Inactive provider")).toBeNull();
    expect(screen.queryByText("Broker")).toBeNull();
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
    expect(screen.queryByText(provider.name)).toBeNull();
    for (const value of ["cloud storage", "object-store"]) {
      fireEvent.change(search, { target: { value } });
      expect(screen.getAllByText(provider.name)).toHaveLength(1);
    }
    fireEvent.click(screen.getByText(provider.name));
    expect(actor.getSnapshot().context).toMatchObject({
      menuType: "advanced",
      integrationDrillDownMenu: {
        isOpen: true,
        level: "integrations",
        selectedRootIntegration: {
          name: provider.name,
          integrationType: provider.type,
        },
      },
    });
    rerender(<AddTaskSidebar open richAddTaskMenuActor={actor} />);
    fireEvent.click(await screen.findByText(connection.name));
    for (const [method, name, taskReferenceName] of operations) {
      fireEvent.click(await screen.findByText(method));
      expect(send).toHaveBeenLastCalledWith(
        expect.objectContaining({
          operation: {
            payload: {
              name,
              taskReferenceName,
              type: TaskType.INTEGRATION,
              description: undefined,
              inputParameters: {
                method,
                integrationName: connection.name,
                integrationType: provider.type,
              },
            },
          },
        }),
      );
    }
  } finally {
    cleanup();
  }
});

it("shows every provider and previews the first eight search matches in list order", async () => {
  vi.spyOn(pluginRegistry, "getNewIntegrationModal").mockReturnValue(
    () => null,
  );
  const providers = Array.from({ length: 14 }, (_, i) => ({
    name: `App ${String(i + 1).padStart(2, "0")}`,
    type: `integration-${i}`,
    category: "MCP",
    enabled: true,
  }));
  vi.mocked(useFetch).mockReturnValue({ data: providers } as ReturnType<
    typeof useFetch
  >);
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
        fetchForMCPIntegrations: async () => ({
          supportedIntegrations: providers,
          availableIntegrations: [],
        }),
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
    for (const provider of providers) {
      expect(screen.getByText(provider.name)).toBeVisible();
    }
    expect(
      screen.queryByRole("button", { name: /show all connected apps/i }),
    ).not.toBeInTheDocument();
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
      await screen.findByText("App 14", {}, { timeout: 2500 }),
    ).toBeVisible();
    expect(screen.getByText("Aardvark App")).toBeVisible();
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
