import { useMemo } from "react";

/**
 * react-data-table-component gives every cell `flex-basis: 0`, so a column is
 * never sized by its content -- it gets `max(minWidth, share of leftover)`.
 * For columns of short, space-free identifiers (task types, statuses) that
 * leaves only bad options: a floor wide enough for the worst-case value, which
 * is dead space on every other row, or the default wrap, which breaks
 * identifiers mid-token (LLM_CHA/T_COMPL/ETE).
 *
 * Measuring the values actually on the page lets the column ask for exactly
 * what it needs: narrow when every row says HTTP, wider when a
 * LLM_INDEX_DOCUMENT shows up.
 */

// cells and headCells are both padded 16px each side (see styles.ts).
const PADDING_X = 32;
// Space the sort arrow takes beside a sortable header label.
const SORT_ICON_PX = 22;
const BODY_FONT = { weight: 300, size: 13 };
const HEAD_FONT = { weight: 600, size: 11 };
// Widest uppercase glyph at 13px, used when canvas measurement is unavailable
// (jsdom stubs measureText to 0).
const FALLBACK_CHAR_PX = 9.2;

let context: CanvasRenderingContext2D | null | undefined;

// `font` is a resolved CSS font shorthand, built once per measurement pass
// rather than per value -- reading the computed family is the expensive part.
const measure = (text: string, font: string): number => {
  if (!text) return 0;
  if (context === undefined) {
    context = document.createElement("canvas").getContext("2d");
  }
  if (!context) return text.length * FALLBACK_CHAR_PX;
  context.font = font;
  const width = context.measureText(text).width;
  return width > 0 ? width : text.length * FALLBACK_CHAR_PX;
};

const fontShorthand = ({ weight, size }: { weight: number; size: number }) => {
  const family = getComputedStyle(document.body).fontFamily || "sans-serif";
  return `${weight} ${size}px ${family}`;
};

/**
 * Width that fits the widest of `values`, floored at the header label so the
 * header itself never clips, and capped at `max` so one outlier cannot take
 * the row over. Returns a px string ready for a column's minWidth/maxWidth.
 */
export const useFitColumnWidth = (
  values: (string | undefined | null)[],
  {
    label,
    max,
    sortable = true,
  }: { label: string; max: number; sortable?: boolean },
): string => {
  // Callers often pass a page of rows that is undefined until the first
  // fetch resolves.
  const key = (values ?? []).filter(Boolean).join("\n");
  return useMemo(() => {
    const headerFloor =
      measure(label.toUpperCase(), fontShorthand(HEAD_FONT)) +
      PADDING_X +
      (sortable ? SORT_ICON_PX : 0);
    const bodyFont = fontShorthand(BODY_FONT);
    const widest = key
      .split("\n")
      .reduce((acc, value) => Math.max(acc, measure(value, bodyFont)), 0);
    const fitted = Math.ceil(Math.max(headerFloor, widest + PADDING_X));
    return `${Math.min(fitted, max)}px`;
  }, [key, label, max, sortable]);
};
