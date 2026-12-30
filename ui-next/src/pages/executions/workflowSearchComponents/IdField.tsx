import ExpandMoreIcon from "@mui/icons-material/ExpandMore";
import {
  Box,
  ButtonBase,
  CircularProgress,
  InputAdornment,
  Menu,
  MenuItem,
} from "@mui/material";
import ConductorInput from "components/ui/inputs/ConductorInput";
import MuiTypography from "components/ui/MuiTypography";
import { useState } from "react";
import { colors } from "theme/tokens/variables";
import { FieldTooltip } from "./FieldTooltip";

export type IdKind = "workflowId" | "correlationId" | "idempotencyKey";
export type IdKindChoice = "auto" | IdKind;

const KINDS: { value: IdKindChoice; label: string; hint: string }[] = [
  {
    value: "auto",
    label: "Any ID",
    hint: "Shows the run with this workflow ID, or else runs with this correlation ID",
  },
  { value: "workflowId", label: "Workflow ID", hint: "Shows the run" },
  {
    value: "correlationId",
    label: "Correlation ID",
    hint: "Shows runs with this correlation ID",
  },
  {
    value: "idempotencyKey",
    label: "Idempotency key",
    hint: "Shows runs with this idempotency key",
  },
];

export interface IdFieldProps {
  value: string;
  onChange: (value: string) => void;
  kind: IdKindChoice;
  onKindChange: (kind: IdKindChoice) => void;
  /** Enter in the field: run the search, which applies the ID. */
  onSubmit: () => void;
  /** True while an "Any ID" value is checked against the server. */
  checking?: boolean;
  notice?: { text: string; error?: boolean };
}

/**
 * The field for an ID from a log, an alert or a teammate. It is a filter like
 * the others: Search (or Enter) adds the ID as a filter chip and the results
 * show the matching runs. The menu inside the field says which kind of ID it
 * is; with "Any ID" the search checks whether it is a workflow ID first.
 */
export function IdField({
  value,
  onChange,
  kind,
  onKindChange,
  onSubmit,
  checking,
  notice,
}: IdFieldProps) {
  const [menuAnchor, setMenuAnchor] = useState<HTMLElement | null>(null);
  const current = KINDS.find((k) => k.value === kind)!;

  return (
    <Box sx={{ flex: "1 1 340px", minWidth: 0 }}>
      <FieldTooltip
        text={notice?.text}
        error={notice?.error}
        open={Boolean(notice)}
        autoHideMs={8000}
        describedById="workflow-search-id-hint"
      >
        <ConductorInput
          id="workflow-search-id-input"
          label="ID"
          placeholder="Workflow ID, correlation ID or idempotency key"
          value={value}
          onTextInputChange={onChange}
          onKeyDown={(e) => {
            if (e.key === "Enter" && !e.metaKey && !e.ctrlKey) {
              e.preventDefault();
              onSubmit();
            }
          }}
          size="small"
          fullWidth
          autoComplete="off"
          error={Boolean(notice?.error)}
          inputProps={{
            spellCheck: false,
            "aria-describedby": "workflow-search-id-hint",
          }}
          InputProps={{
            endAdornment: (
              <InputAdornment position="end" sx={{ gap: 1, mr: -0.5 }}>
                {checking && (
                  <CircularProgress
                    size={14}
                    sx={{ color: colors.gray06 }}
                    aria-label="Checking ID"
                  />
                )}
                <ButtonBase
                  id="workflow-search-id-kind"
                  aria-haspopup="menu"
                  aria-expanded={Boolean(menuAnchor)}
                  aria-label={`ID type: ${current.label}`}
                  onClick={(e) => setMenuAnchor(e.currentTarget)}
                  disableRipple
                  sx={{
                    height: 26,
                    pl: 1.5,
                    pr: 0.5,
                    gap: 0.25,
                    fontFamily: "inherit",
                    fontSize: 12,
                    color: colors.gray06,
                    whiteSpace: "nowrap",
                    borderRadius: "4px",
                    backgroundColor: colors.gray14,
                    "&:hover": { color: colors.black },
                    "&.Mui-focusVisible": {
                      outline: `2px solid ${colors.blueLight}`,
                      outlineOffset: 1,
                    },
                  }}
                >
                  {current.label}
                  <ExpandMoreIcon sx={{ fontSize: 16 }} />
                </ButtonBase>
              </InputAdornment>
            ),
          }}
        />
      </FieldTooltip>
      <Menu
        anchorEl={menuAnchor}
        open={Boolean(menuAnchor)}
        onClose={() => setMenuAnchor(null)}
        anchorOrigin={{ vertical: "bottom", horizontal: "right" }}
        transformOrigin={{ vertical: "top", horizontal: "right" }}
      >
        {KINDS.map((k) => (
          <MenuItem
            key={k.value}
            selected={k.value === kind}
            onClick={() => {
              onKindChange(k.value);
              setMenuAnchor(null);
            }}
            sx={{ display: "block", py: 1.5, maxWidth: 320 }}
          >
            <MuiTypography sx={{ fontSize: 13, fontWeight: 500 }}>
              {k.label}
            </MuiTypography>
            <MuiTypography
              sx={{ fontSize: 12, color: colors.gray06, whiteSpace: "normal" }}
            >
              {k.hint}
            </MuiTypography>
          </MenuItem>
        ))}
      </Menu>
    </Box>
  );
}
