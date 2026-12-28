/**
 * Execution Timeline tab: renders tasks as a Gantt chart with
 * react-vis-timeline (vis-timeline, vis-data, vis-util, uuid). Every bar shows
 * the task's duration from durationRenderer, and each hover tooltip shows the
 * task's start and end timestamps.
 *
 * Guards against:
 * - date-fns upgrades changing duration output. date-fns v3 rendered
 *   "undefinedm 7s" here until durationRenderer stopped using it.
 * - vis-* / uuid upgrades breaking the chart. pnpm overrides force versions
 *   outside what react-vis-timeline declares, and vitest can't load it, so this
 *   is the only test that renders the real chart.
 *
 * All /api calls are mocked and the clock and timezone are pinned, so the
 * snapshot is deterministic. To update the baseline after an intended change:
 *
 *   PLAYWRIGHT_FLAGS="--update-snapshots e2e/execution-timeline.spec.ts" \
 *     docker compose -f docker-compose.snapshots.yml run --rm playwright
 */

import { expect, test, type Page } from "@playwright/test";
import { mockCommonApis } from "./helpers/mockApi";

const EXECUTION_ID = "execution-timeline-demo";
const T0 = Date.UTC(2026, 0, 15, 12, 0, 0); // 2026-01-15 12:00:00 UTC

const workflow = {
  name: "execution_timeline_demo",
  version: 1,
  schemaVersion: 2,
  ownerEmail: "test@example.com",
  timeoutPolicy: "ALERT_ONLY",
  timeoutSeconds: 0,
  inputParameters: [],
  outputParameters: {},
  tasks: [
    {
      name: "set_vars",
      taskReferenceName: "set_vars_ref",
      type: "SET_VARIABLE",
    },
    {
      name: "domains_health_check",
      taskReferenceName: "domains_health_check_ref",
      type: "SIMPLE",
    },
    { name: "http_call", taskReferenceName: "http_call_ref", type: "HTTP" },
    { name: "notify", taskReferenceName: "notify_ref", type: "SIMPLE" },
  ].map((t) => ({ ...t, inputParameters: {}, optional: false, startDelay: 0 })),
};

/**
 * Offsets from T0 in ms. Durations are chosen to hit each durationRenderer
 * format: plain ms (<= 5s), minutes with zero (the "undefinedm" regression),
 * and whole minutes. Two tasks also wait in the queue first, which adds an
 * orange "queue wait" bar before them.
 */
const TASKS = [
  {
    ref: "set_vars_ref",
    status: "COMPLETED",
    scheduled: 0,
    start: 0,
    end: 1_200, // 1200ms
  },
  {
    ref: "domains_health_check_ref",
    status: "COMPLETED",
    scheduled: 1_300, // waits 3278ms
    start: 4_578,
    end: 12_244, // 7666ms -> 0m 7s
  },
  {
    ref: "http_call_ref",
    status: "COMPLETED",
    scheduled: 12_400,
    start: 12_400,
    end: 77_400, // 65s -> 1m 5s
  },
  {
    ref: "notify_ref",
    status: "FAILED",
    scheduled: 77_500, // waits 500ms
    start: 78_000,
    end: 84_900, // 6900ms -> 0m 6s
  },
];

const execution = {
  workflowId: EXECUTION_ID,
  workflowType: workflow.name,
  workflowName: workflow.name,
  workflowVersion: workflow.version,
  version: workflow.version,
  status: "FAILED",
  reasonForIncompletion: "notify failed",
  createTime: T0,
  startTime: T0,
  endTime: T0 + 84_900,
  updateTime: T0 + 84_900,
  input: {},
  output: {},
  workflowDefinition: workflow,
  tasks: TASKS.map((t, index) => {
    const workflowTask = workflow.tasks[index];
    return {
      taskType: workflowTask.type,
      taskDefName: workflowTask.name,
      referenceTaskName: t.ref,
      workflowTask,
      status: t.status,
      executed: true,
      retryCount: 0,
      seq: index + 1,
      taskId: `timeline-task-${index + 1}`,
      workflowInstanceId: EXECUTION_ID,
      workflowType: workflow.name,
      scheduledTime: T0 + t.scheduled,
      startTime: T0 + t.start,
      endTime: T0 + t.end,
      updateTime: T0 + t.end,
      inputData: {},
      outputData: {},
      loopOverTask: false,
      iteration: 0,
    };
  }),
};

async function openTimeline(page: Page) {
  // Registered after mockCommonApis so these win over its /api/** fallback.
  await mockCommonApis(page);
  await page.route(`**/api/metadata/workflow/${workflow.name}**`, (route) =>
    route.fulfill({ json: workflow }),
  );
  await page.route(`**/api/workflow/${EXECUTION_ID}?**`, (route) =>
    route.fulfill({ json: execution }),
  );

  await page.goto(`/execution/${EXECUTION_ID}?tab=timeLine`);
  const chart = page.locator("#execution-timeline-wrapper .vis-timeline");
  await expect(chart).toBeVisible({ timeout: 15_000 });
  return chart;
}

test.use({ timezoneId: "UTC", locale: "en-US" });

test.beforeEach(async ({ page }) => {
  // Fixed "now" a few minutes after the run, so vis-timeline's current-time
  // marker sits outside the chart's range and never moves the snapshot.
  await page.clock.setFixedTime(T0 + 5 * 60_000);
  await page.setViewportSize({ width: 1440, height: 1000 });
});

test("shows a row per task with its duration on each bar", async ({ page }) => {
  const chart = await openTimeline(page);

  await expect(chart.locator(".vis-label")).toHaveText([
    /^set_vars_ref \(set_vars\)/,
    /^domains_health_check\.\.\. \(domains_health_check\)/,
    /^http_call_ref \(http_call\)/,
    /^notify_ref \(notify\)/,
  ]);

  // Task bars, then the two queue-wait bars.
  for (const text of ["1200ms", "0m 7s", "1m 5s", "0m 6s", "3278ms", "500ms"]) {
    await expect(
      chart.locator(".vis-item-content", { hasText: new RegExp(`^${text}$`) }),
    ).toHaveCount(1);
  }
  await expect(chart.locator(".vis-item.status_FAILED")).toHaveCount(1);
  await expect(chart.locator(".vis-item.status_SCHEDULED")).toHaveCount(2);
  await expect(chart).not.toContainText(/undefined|NaN|Invalid/);
});

test("shows status and start/end times in the tooltip", async ({ page }) => {
  const chart = await openTimeline(page);

  await chart
    .locator(".vis-item", { hasText: /^0m 7s$/ })
    .hover({ force: true });
  const tooltip = page.locator(".vis-tooltip");
  await expect(tooltip).toBeVisible();
  await expect(tooltip).toContainText("domains_health_check_ref (COMPLETED)");
  await expect(tooltip).toContainText(
    "2026-01-15 12:00:04 - 2026-01-15 12:00:12",
  );

  await chart.locator(".vis-item", { hasText: /^3278ms$/ }).hover({
    force: true,
  });
  await expect(tooltip).toContainText("Queue Wait Time: 3278ms");
});

test("opens the task's details when its bar is clicked", async ({ page }) => {
  const chart = await openTimeline(page);

  await chart.locator(".vis-item", { hasText: /^1m 5s$/ }).click();
  const panel = page.locator("#execution-page-right-panel");
  await expect(panel).toBeVisible();
  await expect(panel).toContainText("timeline-task-3");
  await expect(panel).toContainText("http_call_ref");
  // The Summary tab's Duration row also comes from durationRenderer.
  await expect(panel.getByText("1m 5s", { exact: true })).toBeVisible();
});

test("timeline snapshot", async ({ page }) => {
  await openTimeline(page);

  await expect(page.locator("#execution-timeline-wrapper")).toHaveScreenshot(
    "execution-timeline.png",
    { animations: "disabled" },
  );
});
