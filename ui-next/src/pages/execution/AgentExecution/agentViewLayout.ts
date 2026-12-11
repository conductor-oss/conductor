/**
 * Layout maths for the agent execution view, kept here so it can be tested
 * without mounting the diagram or the run view.
 *
 * Both numbers these produce used to be hardcoded, which is what made the view
 * behave unlike the workflow view beside it: the diagram opened at a fixed
 * 40px inset whatever the canvas width, and the detail panel opened at a fixed
 * 1125px whatever the window width.
 */

/** Gap left around the graph when it has to be scaled down to fit. */
export const VIEWPORT_PADDING = 40;

export interface Viewport {
  x: number;
  y: number;
  zoom: number;
}

/**
 * Where to put a graph of `layout` size inside a viewport of `viewport` size:
 * centred horizontally, top-aligned vertically because these graphs read top
 * to bottom and the first node should be the one you see.
 *
 * Scales down to fit and never up. Fitting in both directions would blow a
 * two-node graph up to the zoom ceiling just because there is room for it.
 */
export function centeredViewport(
  viewport: { width: number; height: number },
  layout: { width: number; height: number },
  bounds: { minZoom: number } = { minZoom: 0.1 },
): Viewport | null {
  if (
    viewport.width <= 0 ||
    viewport.height <= 0 ||
    layout.width <= 0 ||
    layout.height <= 0
  ) {
    // No layout yet. The caller keeps whatever it already had rather than
    // snapping the view to a corner.
    return null;
  }

  const available = viewport.width - VIEWPORT_PADDING * 2;
  const zoom = Math.max(bounds.minZoom, Math.min(1, available / layout.width));

  return {
    x: (viewport.width - layout.width * zoom) / 2,
    y: VIEWPORT_PADDING,
    zoom,
  };
}

/**
 * The detail panel is sized to match the workflow view's right panel, so the two
 * execution views open the same way: half the pane, kept at least
 * PANEL_MIN_WIDTH wide, and never squeezing the diagram below MIN_DIAGRAM_WIDTH.
 *
 * These are TwoPanesDivider's own numbers — its right pane is width "50%" with
 * minWidth MIN_RIGHT_WIDTH (150), and its drag refuses to move once the left
 * pane would fall under MIN_LEFT_WIDTH (400).
 */
export const PANEL_DEFAULT_FRACTION = 0.5;
/** TwoPanesDivider's MIN_RIGHT_WIDTH. */
export const PANEL_MIN_WIDTH = 150;
/** TwoPanesDivider's MIN_LEFT_WIDTH: what the diagram keeps. */
export const MIN_DIAGRAM_WIDTH = 400;

/**
 * The detail panel's width as a share of its container, so it holds its
 * proportion across window sizes instead of eating a laptop screen.
 *
 * The drag used to clamp with Math.max(300, ...) alone — a floor and no
 * ceiling, so the panel could be dragged past the full width of the pane.
 */
export function clampPanelFraction(
  fraction: number,
  containerWidth: number,
): number {
  if (!Number.isFinite(fraction) || containerWidth <= 0) {
    return PANEL_DEFAULT_FRACTION;
  }
  const minFraction = Math.min(1, PANEL_MIN_WIDTH / containerWidth);
  // On a pane too narrow to give the diagram its 400px, keeping the panel
  // usable wins — the same trade TwoPanesDivider makes by refusing the drag
  // rather than letting either side vanish.
  const maxFraction = Math.max(
    minFraction,
    (containerWidth - MIN_DIAGRAM_WIDTH) / containerWidth,
  );
  return Math.min(maxFraction, Math.max(minFraction, fraction));
}
