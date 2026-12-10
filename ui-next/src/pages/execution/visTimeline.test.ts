import { createRequire } from "node:module";
import { ExecutionTask } from "types/Execution";
import { processTasksToGroupsAndItems } from "./timelineUtils";

// The execution Timeline tab renders through react-vis-timeline, which pulls in
// vis-timeline, vis-data, vis-util and uuid. In Oct 2026 (#1712) pnpm
// overrides forced vis-util 4 -> 5 and uuid 7/8 -> 11, outside the ranges
// react-vis-timeline and vis-data declare. The router test mocks
// react-vis-timeline, so nothing else exercises these packages.
//
// react-vis-timeline itself can't load under vitest: it's CommonJS and
// require()s vis-data's esnext build, whose directory imports only a bundler
// resolves. So these tests load the same installed versions through their
// CommonJS builds, resolved from react-vis-timeline's own location exactly as
// the app resolves them, and drive them the way Timeline.tsx does.

const fromReactVisTimeline = createRequire(
  createRequire(import.meta.url).resolve("react-vis-timeline/package.json"),
);
const { Timeline: VisTimeline } = fromReactVisTimeline("vis-timeline");
const { DataSet } = fromReactVisTimeline("vis-data");

const UUID_V4 =
  /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

const task = (overrides: Record<string, unknown> = {}) =>
  ({
    taskId: "t1",
    referenceTaskName: "first_ref",
    taskType: "SIMPLE",
    status: "COMPLETED",
    scheduledTime: 1_768_469_400_000,
    startTime: 1_768_469_401_000,
    endTime: 1_768_469_408_666,
    workflowTask: {
      name: "first",
      taskReferenceName: "first_ref",
      type: "SIMPLE",
    },
    inputData: {},
    iteration: 0,
    ...overrides,
  }) as unknown as ExecutionTask;

const tasks = [
  task(),
  task({
    taskId: "t2",
    referenceTaskName: "second_ref",
    status: "FAILED",
    startTime: 1_768_469_409_000,
    endTime: 1_768_469_420_000,
    workflowTask: {
      name: "second",
      taskReferenceName: "second_ref",
      type: "SIMPLE",
    },
  }),
];

describe("vis-data DataSet (uuid, vis-util)", () => {
  it("generates uuid v4 ids for items added without one", () => {
    const items = new DataSet();
    const [id] = items.add({ content: "No id", start: 0 });
    expect(String(id)).toMatch(UUID_V4);
    expect(items.get(id)).toMatchObject({ content: "No id" });
  });

  it("keeps explicit ids and supports update, remove and filtering", () => {
    const items = new DataSet([
      { id: "a", group: "g1", content: "A" },
      { id: "b", group: "g2", content: "B" },
    ]);
    items.update({ id: "a", content: "A2" });
    expect(items.get("a")).toMatchObject({ content: "A2" });
    expect(
      items.get({ filter: (i: { group: string }) => i.group === "g2" }),
    ).toHaveLength(1);
    items.remove("b");
    expect(items.length).toBe(1);
  });

  it("emits change events", () => {
    const items = new DataSet();
    const onAdd = vi.fn();
    items.on("add", onAdd);
    items.add({ id: "x", content: "X" });
    expect(onAdd).toHaveBeenCalledWith(
      "add",
      expect.objectContaining({ items: ["x"] }),
      null,
    );
  });
});

describe("vis-timeline with Timeline.tsx's groups, items and options", () => {
  let container: HTMLDivElement;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  let timeline: any;

  beforeEach(() => {
    container = document.createElement("div");
    document.body.appendChild(container);
  });

  afterEach(() => {
    timeline?.destroy();
    container.remove();
  });

  const create = () => {
    const [groups, items] = processTasksToGroupsAndItems(tasks, {});
    const min = items[0].start as Date;
    const max = new Date((items.at(-1)!.end as Date).getTime() + 1000);
    timeline = new VisTimeline(container, [], [], {
      orientation: "top",
      zoomKey: "ctrlKey",
      type: "range",
      stack: false,
      min,
      max,
    });
    timeline.setItems(items);
    timeline.setGroups(groups);
    return { groups, items, min, max };
  };

  it("accepts the groups and items processTasksToGroupsAndItems produces", () => {
    const { groups, items } = create();
    expect(timeline.itemsData.length).toBe(items.length);
    expect(timeline.groupsData.length).toBe(groups.length);
    expect(timeline.itemsData.get(items[0].id)).toMatchObject({
      start: items[0].start,
      end: items[0].end,
    });
  });

  it("renders a group label per task", () => {
    const { groups } = create();
    const labels = container.querySelectorAll(".vis-label");
    expect(labels.length).toBe(groups.length);
  });

  it("supports the window, fit, selection and event calls Timeline.tsx makes", () => {
    const { items, min, max } = create();
    const handler = vi.fn();
    expect(() => {
      timeline.on("rangechanged", handler);
      timeline.off("rangechanged", handler);
      timeline.on("click", handler);
      timeline.setWindow(min, max, { animation: false });
      timeline.fit({ animation: false });
      timeline.setSelection([items[0].id]);
    }).not.toThrow();
    expect(timeline.getSelection()).toEqual([items[0].id]);
    const window = timeline.getWindow();
    expect(window.start).toBeInstanceOf(Date);
    expect(window.end).toBeInstanceOf(Date);
  });
});
