import { Box, Tooltip } from "@mui/material";
import { ReactElement, useEffect, useState } from "react";
import { colors } from "theme/tokens/variables";

/** Hidden on screen, still read by screen readers. */
const visuallyHidden = {
  border: 0,
  clip: "rect(0 0 0 0)",
  height: "1px",
  margin: "-1px",
  overflow: "hidden",
  padding: 0,
  position: "absolute",
  whiteSpace: "nowrap",
  width: "1px",
} as const;

export interface FieldTooltipProps {
  /** Message to show; nothing is shown while it is empty. */
  text?: string | null;
  /** Shown only while true, e.g. while the field has focus. */
  open: boolean;
  error?: boolean;
  /**
   * Hide this long after the message appears. For one-off results such as a
   * refusal; a new message shows it again. Leave unset for help that should
   * stay while `open` is true.
   */
  autoHideMs?: number;
  /** Id of the screen-reader copy, for the field's aria-describedby. */
  describedById: string;
  children: ReactElement;
}

/**
 * Field messages (help, refusals, what a lookup did) shown as a tooltip under
 * the field instead of helper text, so a message never pushes the row below
 * it down or changes the card's height. Hover and focus do not open it; the
 * field decides when. A visually hidden live copy keeps the message available
 * to screen readers, which do not read controlled tooltips.
 */
export function FieldTooltip({
  text,
  open,
  error,
  autoHideMs,
  describedById,
  children,
}: FieldTooltipProps) {
  const [expired, setExpired] = useState(false);
  useEffect(() => {
    setExpired(false);
    if (!text || !autoHideMs) return;
    const timer = setTimeout(() => setExpired(true), autoHideMs);
    return () => clearTimeout(timer);
  }, [text, autoHideMs]);
  const shown = open && Boolean(text) && !expired;
  return (
    <>
      <Tooltip
        open={shown}
        title={text ?? ""}
        placement="bottom-start"
        arrow
        disableHoverListener
        disableFocusListener
        disableTouchListener
        slotProps={{
          popper: { sx: { zIndex: 1250 } },
          tooltip: {
            sx: {
              fontSize: 12,
              lineHeight: 1.4,
              maxWidth: 360,
              ...(error && { backgroundColor: colors.red05 }),
            },
          },
          arrow: { sx: error ? { color: colors.red05 } : {} },
        }}
      >
        {children}
      </Tooltip>
      <Box
        component="span"
        id={describedById}
        aria-live="polite"
        sx={visuallyHidden}
      >
        {shown ? text : ""}
      </Box>
    </>
  );
}
