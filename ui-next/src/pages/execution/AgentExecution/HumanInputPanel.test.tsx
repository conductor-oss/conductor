import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { AgentExecutionTab } from "./AgentExecutionTab";

vi.mock("./AgentRunView", () => ({ AgentRunView: () => null }));

const APPROVAL = { approved: { type: "boolean" }, reason: { type: "string" } };
const ANSWER = { response: { type: "string" } };

function humanTask(
  properties: Record<string, unknown> | undefined,
  extra: Record<string, unknown> = {},
) {
  return {
    taskId: "human-1",
    referenceTaskName: "approve__1",
    taskType: "HUMAN",
    status: "IN_PROGRESS",
    inputData: {
      tool_name: "issue_refund",
      parameters: { amount: 79.99 },
      ...(properties && { response_schema: { type: "object", properties } }),
    },
    ...extra,
  };
}

function tab(tasks: unknown[], status = "RUNNING") {
  const execution = {
    workflowId: "wf-1",
    workflowName: "refunds",
    status,
    input: {},
    output: {},
    tasks,
  };
  return (
    <MemoryRouter>
      <AgentExecutionTab execution={execution as any} />
    </MemoryRouter>
  );
}

const button = (name: string) => screen.queryByRole("button", { name });
const fetchMock = vi.fn();

function sentAnswer() {
  const [url, request] = fetchMock.mock.calls[0];
  expect(url).toBe("/api/agent/wf-1/respond");
  return JSON.parse(request.body);
}

beforeEach(() => {
  fetchMock.mockReset().mockResolvedValue({ ok: true });
  vi.stubGlobal("fetch", fetchMock);
});
afterEach(() => vi.unstubAllGlobals());

it("approves a running execution that waits for a person", async () => {
  render(tab([humanTask(APPROVAL)]));

  expect(screen.getByText("issue_refund")).toBeInTheDocument();
  expect(screen.getByText(/79\.99/)).toBeInTheDocument();
  expect(button("Send answer")).toBeNull();
  fireEvent.click(button("Approve")!);

  await waitFor(() => expect(button("Approve")).toBeNull());
  expect(sentAnswer()).toEqual({ approved: true });
});

it("rejects with a reason", async () => {
  render(tab([humanTask(APPROVAL)]));

  fireEvent.click(button("Reject")!);
  fireEvent.change(screen.getByPlaceholderText(/Rejection reason/), {
    target: { value: "too much" },
  });
  fireEvent.click(button("Confirm Reject")!);

  await waitFor(() => expect(button("Approve")).toBeNull());
  expect(sentAnswer()).toEqual({ approved: false, reason: "too much" });
});

it("asks for text when the agent expects an answer, not an approval", async () => {
  render(tab([humanTask(ANSWER)]));

  expect(button("Approve")).toBeNull();
  fireEvent.change(screen.getByLabelText("Answer"), {
    target: { value: "Paris" },
  });
  fireEvent.click(button("Send answer")!);

  await waitFor(() => expect(button("Send answer")).toBeNull());
  expect(sentAnswer()).toEqual({ response: "Paris" });
});

it("offers both when the agent accepts an approval or an answer", () => {
  render(tab([humanTask({ ...APPROVAL, ...ANSWER })]));

  expect(button("Approve")).toBeInTheDocument();
  expect(button("Send answer")).toBeInTheDocument();
});

it("offers the agents to pick from for the manual strategy", async () => {
  render(tab([humanTask({ selected: { enum: ["writer", "editor"] } })]));

  expect(button("Approve")).toBeNull();
  fireEvent.click(button("Run selected agent")!);

  await waitFor(() => expect(fetchMock).toHaveBeenCalled());
  expect(sentAnswer()).toEqual({ selected: "writer" });
});

it("assumes an approval when the task has no schema", () => {
  render(tab([humanTask(undefined)]));

  expect(button("Approve")).toBeInTheDocument();
});

it("asks again when the agent waits a second time", async () => {
  const { rerender } = render(tab([humanTask(APPROVAL)]));
  fireEvent.click(button("Approve")!);
  await waitFor(() => expect(button("Approve")).toBeNull());

  rerender(
    tab([
      humanTask(APPROVAL, { status: "COMPLETED" }),
      humanTask(APPROVAL, { taskId: "human-2" }),
    ]),
  );

  expect(button("Approve")).toBeInTheDocument();
});

it("keeps the form and shows the error when the answer isn't accepted", async () => {
  fetchMock.mockResolvedValue({
    ok: false,
    status: 500,
    text: async () => "boom",
  });
  render(tab([humanTask(APPROVAL)]));

  fireEvent.click(button("Approve")!);

  expect(await screen.findByText(/respond failed \(500\): boom/)).toBeVisible();
  expect(button("Approve")).toBeInTheDocument();
});

it.each([
  ["no step waits for a person", "RUNNING", "COMPLETED"],
  ["the execution was paused by hand", "PAUSED", "COMPLETED"],
])("stays hidden when %s", (_case, status, taskStatus) => {
  render(tab([humanTask(APPROVAL, { status: taskStatus })], status));

  expect(button("Approve")).toBeNull();
});
