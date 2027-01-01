import CheckIcon from "@mui/icons-material/Check";
import { Box, ButtonBase, Tooltip } from "@mui/material";
import MuiTypography from "components/ui/MuiTypography";
import { colors } from "theme/tokens/variables";
import { WorkflowExecutionStatus } from "types/Execution";
import { getChipStatusColor } from "utils/helpers";
import { humanizeStatus } from "utils/utils";

/**
 * Failures lead because triage is the reason most people open this page; a
 * wider gap separates them from the in-flight and finished states.
 */
const STATUS_GROUPS = [
  [
    WorkflowExecutionStatus.FAILED,
    WorkflowExecutionStatus.TIMED_OUT,
    WorkflowExecutionStatus.TERMINATED,
  ],
  [
    WorkflowExecutionStatus.RUNNING,
    WorkflowExecutionStatus.PAUSED,
    WorkflowExecutionStatus.COMPLETED,
  ],
];

export interface StatusStripProps {
  status: string[];
  onChange: (status: string[]) => void;
  /** Set when the query text already constrains status. */
  disabledReason?: string;
}

/**
 * Status filter as independent toggle pills, not tabs: any number can be on
 * at once, and none on means every status. Each pill is shaped and colored
 * like the status pills in the results, and a selected one fills with that
 * color and gains a check, so the filter reads as "show these states".
 */
export function StatusStrip({
  status,
  onChange,
  disabledReason,
}: StatusStripProps) {
  const disabled = Boolean(disabledReason);
  const toggle = (value: string) =>
    onChange(
      status.includes(value)
        ? status.filter((s) => s !== value)
        : [...status, value],
    );

  const renderPill = (value: WorkflowExecutionStatus) => {
    const selected = status.includes(value);
    const tint = getChipStatusColor(value);
    return (
      <ButtonBase
        key={value}
        id={`status-strip-${value.toLowerCase()}`}
        aria-pressed={selected}
        disabled={disabled}
        disableRipple
        onClick={() => toggle(value)}
        sx={{
          display: "inline-flex",
          alignItems: "center",
          gap: 1.5,
          height: 28,
          pl: 2.5,
          pr: 3,
          fontFamily: "inherit",
          fontSize: 12,
          fontWeight: selected ? 500 : 400,
          lineHeight: 1,
          whiteSpace: "nowrap",
          borderRadius: "100px",
          border: "1px solid",
          borderColor: selected ? "transparent" : colors.sidebarFaintGrey,
          backgroundColor: selected ? tint : "background.paper",
          color: selected ? colors.black : colors.sidebarGrey,
          "&:hover": {
            borderColor: selected ? "transparent" : colors.greyText2,
            color: colors.black,
          },
          "&.Mui-focusVisible": {
            outline: `2px solid ${colors.blueLight}`,
            outlineOffset: 2,
          },
          "&.Mui-disabled": { opacity: 0.5 },
        }}
      >
        {/* Dot and check share a fixed slot so toggling never moves the label. */}
        <Box
          component="span"
          aria-hidden
          sx={{
            width: 14,
            height: 14,
            flexShrink: 0,
            display: "inline-flex",
            alignItems: "center",
            justifyContent: "center",
          }}
        >
          {selected ? (
            <CheckIcon sx={{ fontSize: 14 }} />
          ) : (
            <Box
              component="span"
              sx={{
                width: 8,
                height: 8,
                borderRadius: "50%",
                backgroundColor: tint,
              }}
            />
          )}
        </Box>
        {/* The hidden bold copy reserves the selected width in the same cell. */}
        <Box
          component="span"
          data-label={humanizeStatus(value)}
          sx={{
            display: "inline-grid",
            "&::after": {
              content: "attr(data-label)",
              fontWeight: 500,
              visibility: "hidden",
              height: 0,
              overflow: "hidden",
            },
          }}
        >
          {humanizeStatus(value)}
        </Box>
      </ButtonBase>
    );
  };

  // Matches the search card's phone layout (ExecutionSearch's container).
  const narrowCard = "@container execution-search (max-width: 599px)";
  const row = (
    <Box
      role="group"
      aria-labelledby="status-filter-label"
      sx={{
        display: "flex",
        alignItems: "center",
        flexWrap: "wrap",
        columnGap: 4,
        rowGap: 2,
      }}
    >
      <MuiTypography
        id="status-filter-label"
        sx={{
          fontSize: 12,
          color: colors.gray06,
          minWidth: 40,
          // On a narrow card the label takes the first line and shares it
          // with Clear, so the hidden Clear never holds a line of its own.
          [narrowCard]: { order: -2, flex: "1 0 calc(100% - 80px)" },
        }}
      >
        Status
      </MuiTypography>
      {STATUS_GROUPS.map((group, i) => (
        <Box key={i} sx={{ display: "flex", flexWrap: "wrap", gap: 1.5 }}>
          {group.map(renderPill)}
        </Box>
      ))}
      <ButtonBase
        id="status-strip-all"
        disableRipple
        disabled={disabled}
        onClick={() => onChange([])}
        tabIndex={status.length > 0 ? 0 : -1}
        aria-hidden={status.length === 0}
        sx={{
          height: 28,
          px: 1,
          fontFamily: "inherit",
          fontSize: 12,
          color: colors.blueLightMode,
          borderRadius: "4px",
          display: "inline-flex",
          // Hidden, not removed, so the row keeps its width when it appears.
          visibility: status.length > 0 ? "visible" : "hidden",
          [narrowCard]: { order: -1, ml: "auto" },
          "&:hover": { textDecoration: "underline" },
          "&.Mui-focusVisible": {
            outline: `2px solid ${colors.blueLight}`,
            outlineOffset: 1,
          },
        }}
      >
        Clear
      </ButtonBase>
    </Box>
  );

  return disabled ? (
    <Tooltip title={disabledReason} placement="bottom-start">
      <Box>{row}</Box>
    </Tooltip>
  ) : (
    row
  );
}
