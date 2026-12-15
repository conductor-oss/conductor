import CalendarTodayIcon from "@mui/icons-material/CalendarToday";
import { Box, ButtonBase, Tooltip } from "@mui/material";
import MuiTypography from "components/ui/MuiTypography";
import { colors } from "theme/tokens/variables";
import {
  DateControlComponent,
  DateControlComponentProps,
  DateControlHandle,
} from "../DateControlComponent";
import { forwardRef, useImperativeHandle, useRef } from "react";

export interface DatePickerButtonProps extends Omit<
  DateControlComponentProps,
  | "toDisplayTime"
  | "setToDisplayTime"
  | "endTimeStart"
  | "onEndFromChange"
  | "endTime"
  | "onEndToChange"
> {
  /** Called when this picker opens so the sibling picker can be closed. */
  onOpen?: () => void;
}

/** Imperative handle exposed so a sibling picker can close this one. */
export interface DatePickerButtonHandle {
  close: () => void;
}

export const DatePickerButton = forwardRef<
  DatePickerButtonHandle,
  DatePickerButtonProps
>(function DatePickerButton({ onOpen, ...pickerProps }, ref) {
  const innerRef = useRef<DateControlHandle>(null);

  useImperativeHandle(ref, () => ({
    close: () => innerRef.current?.close(),
  }));

  // DateControlComponent declares `disabled` but never reads it, so a picker
  // the query has taken over would keep showing a range that is not applied.
  // Render the truth instead: the label and "Set in query", not interactive.
  if (pickerProps.disabled) {
    return (
      <Tooltip
        title={`Your query sets ${pickerProps.startTimeLabel ?? "this time"}, so this picker is off. Remove it from the query to use the picker.`}
      >
        <Box
          tabIndex={0}
          role="note"
          aria-label={`${pickerProps.startTimeLabel ?? "Time"}: set in query`}
          sx={{
            display: "inline-flex",
            alignItems: "center",
            gap: 0.75,
            height: 36,
            pl: 1.25,
            pr: 1.5,
            border: "1px dashed",
            borderColor: colors.sidebarFaintGrey,
            borderRadius: 1,
            color: colors.gray06,
            "&:focus-visible": {
              outline: (t) => `2px solid ${t.palette.primary.main}`,
              outlineOffset: 2,
            },
          }}
        >
          <CalendarTodayIcon sx={{ fontSize: 14, flexShrink: 0 }} />
          <MuiTypography sx={{ fontSize: 13, fontWeight: 500, lineHeight: 1 }}>
            {pickerProps.startTimeLabel}:
          </MuiTypography>
          <MuiTypography sx={{ fontSize: 13, lineHeight: 1, color: "inherit" }}>
            Set in query
          </MuiTypography>
        </Box>
      </Tooltip>
    );
  }

  return (
    <ButtonBase
      onClick={() => {
        innerRef.current?.toggle();
        onOpen?.();
      }}
      sx={{
        display: "inline-flex",
        alignItems: "center",
        gap: 0.75,
        height: 36,
        pl: 1.25,
        pr: 1,
        border: "1px solid",
        borderColor: (t) =>
          t.palette.mode === "dark"
            ? "rgba(255,255,255,0.23)"
            : "rgba(0,0,0,0.23)",
        borderRadius: 1,
        transition: "border-color 0.15s",
        "&:hover": { borderColor: "primary.main" },
        ".MuiTypography-root": { lineHeight: 1 },
      }}
    >
      <CalendarTodayIcon
        sx={{
          fontSize: 14,
          color: "text.secondary",
          flexShrink: 0,
          pointerEvents: "none",
        }}
      />
      {/* Stop clicks on DateControlComponent's internal elements from
          bubbling to the ButtonBase — otherwise both the inner onClick and
          the ButtonBase onClick fire, causing a double-toggle that cancels. */}
      <Box onClick={(e) => e.stopPropagation()}>
        <DateControlComponent
          ref={innerRef}
          {...pickerProps}
          toDisplayTime=""
          setToDisplayTime={() => {}}
          endTimeStart=""
          onEndFromChange={() => {}}
          endTime=""
          onEndToChange={() => {}}
        />
      </Box>
    </ButtonBase>
  );
});
