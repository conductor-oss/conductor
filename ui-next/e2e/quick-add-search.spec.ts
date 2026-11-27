import { expect, test } from "@playwright/test";
import { mockCommonApis, mockSwitchWorkflowDef } from "./helpers/mockApi";

test("keeps the original three-task preview and opens the remaining results when Connected Apps is absent", async ({
  page,
}) => {
  await mockCommonApis(page);
  await mockSwitchWorkflowDef(page);
  const workers = [
    "Catalog",
    ...Array.from({ length: 9 }, (_, i) => `Catalog ${i + 1}`),
    "Archive Catalog",
  ];
  await page.route("**/api/metadata/taskdefs**", (route) =>
    route.fulfill({ json: workers.map((name) => ({ name })) }),
  );
  await page.goto("/workflowDef/five_case_switch/1");
  await page.locator("#ADD-start-south-port").click();
  const search = page.getByPlaceholder("Search tasks...");
  await search.fill("catalog");
  for (const name of ["Catalog", "Catalog 1", "Catalog 2"]) {
    await expect(page.getByText(name, { exact: true })).toBeVisible();
  }
  await expect(page.getByText("Catalog 3", { exact: true })).toHaveCount(0);
  await page.getByText("+8 more", { exact: true }).click();
  await expect(page.getByPlaceholder("Search tasks...")).toHaveValue("catalog");
  await expect(
    page.getByText("Archive Catalog", { exact: true }),
  ).toBeVisible();
});
