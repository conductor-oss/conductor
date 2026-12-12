/**
 * Prefixed-deployment smoke tests.
 *
 * Run these with a base path configured for the dev server, e.g.:
 *   VITE_PUBLIC_URL=/conductor/ pnpm exec playwright test e2e/base-path.spec.ts
 *
 * The tests are skipped without VITE_PUBLIC_URL so the default `pnpm test:e2e`
 * run (root deployment) is unaffected.
 */

import { expect, test } from "@playwright/test";
import { mockCommonApis } from "./helpers/mockApi";

// Keep "/" as the sentinel for a root deployment: stripping the trailing
// slash from "/" yields "", which would make the skip guard below ineffective
// and turn `href.includes("")` into a match for every link.
const configuredBase =
  (process.env.VITE_PUBLIC_URL || "/").replace(/\/+$/, "") || "/";

test.skip(configuredBase === "/", "requires VITE_PUBLIC_URL=/conductor/");

test.beforeEach(async ({ page }) => {
  await mockCommonApis(page);
});

test("nested routes load under the configured base path", async ({ page }) => {
  await page.goto(`${configuredBase}/`);
  await expect(page.locator("#main-content")).toBeVisible();
  await expect(page).toHaveURL(new RegExp(`${configuredBase}/(executions)?$`));

  // Direct navigation to a nested route, followed by a browser refresh.
  await page.goto(`${configuredBase}/executions`);
  await expect(page.locator("#main-content")).toBeVisible();
  await page.reload();
  await expect(page.locator("#main-content")).toBeVisible();
  await expect(page).toHaveURL(
    new RegExp(`${configuredBase}/executions(\\?|$)`),
  );
});

test("no duplicate prefix appears in navigation URLs", async ({ page }) => {
  await page.goto(`${configuredBase}/executions`);
  await expect(page.locator("#main-content")).toBeVisible();

  const hrefs = await page.evaluate(() =>
    Array.from(document.querySelectorAll("a[href]"))
      .map((a) => a.getAttribute("href") || "")
      .filter((href) => href.startsWith("/")),
  );
  const doubled = `${configuredBase}${configuredBase}`;
  expect(hrefs.some((href) => href.includes(doubled))).toBe(false);
});
