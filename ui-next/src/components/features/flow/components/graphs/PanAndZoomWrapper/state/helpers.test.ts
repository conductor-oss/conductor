import { applyZoomToCursor, calculateZoomPosition } from "./helpers";
import { PanAndZoomMachineContext } from "./types";

const zoomCases = [
  {
    description: "Zoom out with same cursor position",
    currentPosition: { x: 100, y: 100 },
    cursorPosition: { x: 100, y: 100 },
    oldZoom: 0.5,
    newZoom: 0.6,
    expected: {
      position: {
        x: 100,
        y: 100,
      },
      zoom: 0.6,
    },
  },
  {
    description: "Zoom out with different cursor position",
    currentPosition: { x: 100, y: 100 },
    cursorPosition: { x: 200, y: 200 },
    oldZoom: 0.5,
    newZoom: 0.6,
    expected: {
      position: {
        x: 80,
        y: 80,
      },
      zoom: 0.6,
    },
  },
  {
    description: "Zoom in with same cursor position",
    currentPosition: { x: 100, y: 100 },
    cursorPosition: { x: 100, y: 100 },
    oldZoom: 0.5,
    newZoom: 0.4,
    expected: {
      position: {
        x: 100,
        y: 100,
      },
      zoom: 0.4,
    },
  },
  {
    description: "Zoom in with different cursor position",
    currentPosition: { x: 100, y: 100 },
    cursorPosition: { x: 200, y: 200 },
    oldZoom: 0.5,
    newZoom: 0.4,
    expected: {
      position: {
        x: 120,
        y: 120,
      },
      zoom: 0.4,
    },
  },
];

describe("Testing applyZoomToCursor function", () => {
  test.each(zoomCases)(
    "Testing $description: given $oldZoom and $newZoom as arguments, returns $expected",
    ({ oldZoom, newZoom, currentPosition, cursorPosition, expected }) => {
      const result = applyZoomToCursor(
        currentPosition,
        cursorPosition,
        oldZoom,
        newZoom,
      );

      expect(result).toMatchObject(expected);
    },
  );
});

describe("Testing calculateZoomPosition function", () => {
  const contextWith = (partial: Partial<PanAndZoomMachineContext>) =>
    partial as PanAndZoomMachineContext;

  test.each([
    { zoom: 1, newZoom: 0.5, expectedX: 200 },
    { zoom: 0.5, newZoom: 1, expectedX: 0 },
  ])(
    "Keeps the horizontal center of the diagram when zooming from $zoom to $newZoom",
    ({ zoom, newZoom, expectedX }) => {
      const width = 400;
      const position = { x: 100, y: 50 };

      const result = calculateZoomPosition({
        context: contextWith({ layout: { width }, position, zoom }),
        newZoom,
      });

      expect(result).toEqual({
        zoom: newZoom,
        position: { x: expectedX, y: 50 },
      });
      expect(result.position.x + (width * newZoom) / 2).toBe(
        position.x + (width * zoom) / 2,
      );
    },
  );

  test("Keeps the position when there is no layout yet", () => {
    const position = { x: 100, y: 50 };

    expect(
      calculateZoomPosition({
        context: contextWith({ position, zoom: 1 }),
        newZoom: 0.5,
      }),
    ).toEqual({ zoom: 0.5, position });
  });
});
