/**
 * The agent execution view laid itself out in fixed pixels while the workflow
 * view beside it measured its container, which is why it looked different:
 *
 *  - the diagram opened at a fixed { x: 40, y: 40 }, so a small graph hugged
 *    the left edge of a wide canvas, and opening the detail panel left the
 *    nodes sitting behind it instead of re-centring;
 *  - the detail panel opened at a fixed 1125px — 44% of a 2560 screen, and
 *    more than the whole content area on a laptop — and its drag clamped with
 *    a floor only, so it could be dragged past the width of the pane.
 */
import { describe, expect, it } from "vitest";
import {
  centeredViewport,
  clampPanelFraction,
  MIN_DIAGRAM_WIDTH,
  PANEL_DEFAULT_FRACTION,
  PANEL_MIN_WIDTH,
  VIEWPORT_PADDING,
} from "./agentViewLayout";

describe("centeredViewport", () => {
  it("centres a small graph instead of pinning it to the left edge", () => {
    // The duration-probe case: a two-node graph in a wide pane.
    const view = centeredViewport(
      { width: 2150, height: 900 },
      { width: 450, height: 320 },
    );

    expect(view).not.toBeNull();
    expect(view!.x).toBe((2150 - 450) / 2);
    expect(view!.zoom).toBe(1);
  });

  it("never scales a small graph up to fill the pane", () => {
    // Fitting in both directions would take this to the zoom ceiling purely
    // because there is room; 100% is the right size for a graph that fits.
    const view = centeredViewport(
      { width: 2150, height: 900 },
      { width: 450, height: 320 },
    );

    expect(view!.zoom).toBe(1);
  });

  it("scales down a graph wider than the pane, and still centres it", () => {
    const view = centeredViewport(
      { width: 1000, height: 800 },
      { width: 1840, height: 600 },
    );

    const expectedZoom = (1000 - VIEWPORT_PADDING * 2) / 1840;
    expect(view!.zoom).toBeCloseTo(expectedZoom, 10);
    expect(view!.x).toBeCloseTo((1000 - 1840 * expectedZoom) / 2, 10);
  });

  it("honours the zoom floor rather than shrinking without limit", () => {
    const view = centeredViewport(
      { width: 300, height: 300 },
      { width: 100_000, height: 400 },
      { minZoom: 0.1 },
    );

    expect(view!.zoom).toBe(0.1);
  });

  it("keeps the graph top-aligned, since these read top to bottom", () => {
    const view = centeredViewport(
      { width: 1200, height: 2000 },
      { width: 400, height: 300 },
    );

    expect(view!.y).toBe(VIEWPORT_PADDING);
  });

  it("returns null before there is anything to centre", () => {
    // The caller keeps its current view rather than snapping to a corner.
    expect(
      centeredViewport({ width: 0, height: 0 }, { width: 0, height: 0 }),
    ).toBeNull();
    expect(
      centeredViewport({ width: 1200, height: 800 }, { width: 0, height: 0 }),
    ).toBeNull();
    expect(
      centeredViewport({ width: 0, height: 800 }, { width: 400, height: 300 }),
    ).toBeNull();
  });

  it("re-centres on a narrower pane, which is what opening the panel does", () => {
    const layout = { width: 450, height: 320 };
    const wide = centeredViewport({ width: 2150, height: 900 }, layout)!;
    const narrow = centeredViewport({ width: 1400, height: 900 }, layout)!;

    expect(narrow.x).toBeLessThan(wide.x);
    expect(narrow.x).toBe((1400 - 450) / 2);
  });
});

describe("clampPanelFraction", () => {
  it("keeps an ordinary drag as the share the user dragged to", () => {
    expect(clampPanelFraction(0.4, 2000)).toBe(0.4);
  });

  it("stops the panel squeezing the diagram below its minimum", () => {
    // The old clamp was Math.max(300, ...): a floor and no ceiling at all, so
    // the panel could be dragged past the full width of the pane.
    expect(clampPanelFraction(0.95, 2000)).toBeCloseTo(
      (2000 - MIN_DIAGRAM_WIDTH) / 2000,
      10,
    );
    expect(clampPanelFraction(5, 2000)).toBeCloseTo(
      (2000 - MIN_DIAGRAM_WIDTH) / 2000,
      10,
    );
  });

  it("keeps the panel at least as wide as the workflow view allows its own", () => {
    expect(clampPanelFraction(0.01, 2000)).toBeCloseTo(
      PANEL_MIN_WIDTH / 2000,
      10,
    );
  });

  it("keeps the panel usable when the pane cannot give the diagram its 400px", () => {
    // 500px pane: the diagram's 400 would leave 100, under the panel's 150.
    // The panel's minimum wins rather than either side vanishing.
    expect(clampPanelFraction(0.9, 500)).toBeCloseTo(PANEL_MIN_WIDTH / 500, 10);
    expect(clampPanelFraction(0.1, 500)).toBeCloseTo(PANEL_MIN_WIDTH / 500, 10);
  });

  it("falls back to the default when there is nothing to measure against", () => {
    expect(clampPanelFraction(0.4, 0)).toBe(PANEL_DEFAULT_FRACTION);
    expect(clampPanelFraction(Number.NaN, 2000)).toBe(PANEL_DEFAULT_FRACTION);
  });

  it("opens at the same share as the workflow view's right panel", () => {
    // TwoPanesDivider renders its right pane at width "50%".
    expect(PANEL_DEFAULT_FRACTION).toBe(0.5);
    // And borrows its two bounds, so the two views behave alike when dragged.
    expect(PANEL_MIN_WIDTH).toBe(150);
    expect(MIN_DIAGRAM_WIDTH).toBe(400);
  });
});
