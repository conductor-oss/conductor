import { Checkbox } from "@mui/material";
import ButtonBase from "@mui/material/ButtonBase";
import MuiTypography from "components/ui/MuiTypography";

export interface ExcludeSubToggleProps {
  checked: boolean;
  label: string;
  onChange: (checked: boolean) => void;
}

/**
 * A plain checkbox and label: a secondary option, so it carries no border of
 * its own and does not compete with the filters around it.
 */
export function ExcludeSubToggle({
  checked,
  label,
  onChange,
}: ExcludeSubToggleProps) {
  return (
    <ButtonBase
      id="exclude-sub-executions"
      role="checkbox"
      aria-checked={checked}
      disableRipple
      onClick={() => onChange(!checked)}
      sx={{
        display: "inline-flex",
        alignItems: "center",
        gap: 0.75,
        height: 36,
        pl: 0.5,
        pr: 1.25,
        flex: "0 0 auto",
        fontFamily: "inherit",
        borderRadius: 1,
        "&:hover .MuiCheckbox-root": { color: "primary.main" },
        "&.Mui-focusVisible": {
          outline: (t) => `2px solid ${t.palette.primary.main}`,
          outlineOffset: 2,
        },
      }}
    >
      <Checkbox
        checked={checked}
        size="small"
        disableRipple
        tabIndex={-1}
        inputProps={{ "aria-hidden": true }}
        sx={{ p: 0.5, pointerEvents: "none" }}
      />
      <MuiTypography
        sx={{ fontSize: 13, fontWeight: 500, whiteSpace: "nowrap" }}
      >
        {label}
      </MuiTypography>
    </ButtonBase>
  );
}
