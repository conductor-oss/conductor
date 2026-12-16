/**
 * The Type column was either dead space on every row that says HTTP (a floor
 * wide enough for LLM_GENERATE_EMBEDDINGS) or broken mid-token by the table's
 * default wrap. useFitColumnWidth sizes it to the values actually on the page.
 *
 * Text measurement is stubbed so these assert the sizing rules, not font
 * metrics: the fake context reports PX_PER_CHAR per character, and the last
 * block covers the fallback for environments with no canvas at all.
 */
import { renderHook } from "@testing-library/react";
import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import { useFitColumnWidth } from "./fitColumnWidth";

const PX_PER_CHAR = 10;
const PADDING_X = 32;
const SORT_ICON_PX = 22;

const realGetContext = HTMLCanvasElement.prototype.getContext;

beforeAll(() => {
  HTMLCanvasElement.prototype.getContext = vi.fn(() => ({
    font: "",
    measureText: (text: string) => ({ width: text.length * PX_PER_CHAR }),
  })) as unknown as typeof realGetContext;
});

afterAll(() => {
  HTMLCanvasElement.prototype.getContext = realGetContext;
});

const widthOf = (
  values: (string | undefined | null)[],
  options: { label?: string; max?: number; sortable?: boolean } = {},
) =>
  renderHook(() =>
    useFitColumnWidth(values, { label: "Type", max: 250, ...options }),
  ).result.current;

// "TYPE" is 4 characters once uppercased.
const HEADER_FLOOR = 4 * PX_PER_CHAR + PADDING_X + SORT_ICON_PX;

describe("useFitColumnWidth", () => {
  it("fits the widest value on the page", () => {
    expect(widthOf(["HTTP", "LLM_INDEX_DOCUMENT", "INLINE"])).toBe(
      `${"LLM_INDEX_DOCUMENT".length * PX_PER_CHAR + PADDING_X}px`,
    );
  });

  it("grows when a longer value appears, which is the point of it", () => {
    const narrow = parseInt(widthOf(["HTTP", "INLINE"]), 10);
    const wide = parseInt(widthOf(["HTTP", "LLM_INDEX_DOCUMENT"]), 10);

    expect(wide).toBeGreaterThan(narrow);
  });

  it("never goes under the header, so the header itself cannot clip", () => {
    // HTTP alone is 72px of content, narrower than the "TYPE" header.
    expect(widthOf(["HTTP"])).toBe(`${HEADER_FLOOR}px`);
  });

  it("drops the sort-arrow allowance when the column is not sortable", () => {
    expect(widthOf(["HTTP"], { sortable: false })).toBe(
      `${HEADER_FLOOR - SORT_ICON_PX}px`,
    );
  });

  it("caps at max so one outlier cannot take the row over", () => {
    expect(widthOf(["LLM_GENERATE_EMBEDDINGS"], { max: 250 })).toBe("250px");
  });

  it("falls back to the header when the page has no values yet", () => {
    expect(widthOf([])).toBe(`${HEADER_FLOOR}px`);
  });

  it("survives row data that is undefined before the first fetch", () => {
    // This threw "Cannot read properties of undefined (reading 'map')" and
    // took the execution page down behind its error boundary.
    expect(() => widthOf(undefined as unknown as string[])).not.toThrow();
    expect(widthOf(undefined as unknown as string[])).toBe(`${HEADER_FLOOR}px`);
  });

  it("ignores empty cells rather than measuring them", () => {
    expect(widthOf([undefined, null, "", "HTTP"])).toBe(`${HEADER_FLOOR}px`);
  });

  it("returns a whole number of pixels", () => {
    expect(widthOf(["LLM_INDEX_DOCUMENT"])).toMatch(/^\d+px$/);
  });
});

describe("useFitColumnWidth without canvas", () => {
  it("estimates from character count instead of throwing", async () => {
    // jsdom and SSR have no 2d context; measurement has to degrade, not fail.
    vi.resetModules();
    HTMLCanvasElement.prototype.getContext = vi.fn(
      () => null,
    ) as unknown as typeof realGetContext;

    const { useFitColumnWidth: fresh } = await import("./fitColumnWidth");
    const width = renderHook(() =>
      fresh(["LLM_INDEX_DOCUMENT"], { label: "Type", max: 250 }),
    ).result.current;

    // 18 characters at the 9.2px fallback, plus padding.
    expect(width).toBe(`${Math.ceil(18 * 9.2) + PADDING_X}px`);
  });
});
