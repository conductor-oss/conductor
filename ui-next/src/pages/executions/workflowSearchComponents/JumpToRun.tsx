import ArrowForwardIcon from "@mui/icons-material/ArrowForward";
import ExpandMoreIcon from "@mui/icons-material/ExpandMore";
import {
  Box,
  ButtonBase,
  CircularProgress,
  IconButton,
  InputAdornment,
  Menu,
  MenuItem,
  Tooltip,
} from "@mui/material";
import ConductorInput from "components/ui/inputs/ConductorInput";
import MuiTypography from "components/ui/MuiTypography";
import { fetchWithContext, useFetchContext } from "plugins/fetch";
import { useState } from "react";
import { colors } from "theme/tokens/variables";
import { useAuthHeaders } from "utils/query";
import { unsearchableReason } from "./searchQuery";
import { compactFields } from "./searchStyles";

export type IdKind = "workflowId" | "correlationId" | "idempotencyKey";
type KindChoice = "auto" | IdKind;

const KINDS: { value: KindChoice; label: string; hint: string }[] = [
  {
    value: "auto",
    label: "Any ID",
    hint: "Opens the run if it's a workflow ID, otherwise filters by correlation ID",
  },
  { value: "workflowId", label: "Workflow ID", hint: "Opens the run" },
  {
    value: "correlationId",
    label: "Correlation ID",
    hint: "Filters the results",
  },
  {
    value: "idempotencyKey",
    label: "Idempotency key",
    hint: "Filters the results",
  },
];

export interface JumpToRunProps {
  /** Opens the execution page for a workflow ID. */
  onOpenExecution: (workflowId: string) => void;
  /** Filters the results by a correlation ID or idempotency key. */
  onFindRuns: (kind: Exclude<IdKind, "workflowId">, value: string) => void;
}

/**
 * One field for people holding an ID from a log, an alert or a teammate, and
 * the only place IDs are added. The ID type and the go arrow live inside the
 * field, so it stays a single control at any width. With "Any ID" the server
 * decides: a run with this workflow ID opens, anything else filters the
 * results as a correlation ID.
 */
export function JumpToRun({ onOpenExecution, onFindRuns }: JumpToRunProps) {
  const fetchContext = useFetchContext();
  const authHeaders = useAuthHeaders();
  const [value, setValue] = useState("");
  const [choice, setChoice] = useState<KindChoice>("auto");
  const [menuAnchor, setMenuAnchor] = useState<HTMLElement | null>(null);
  const [checking, setChecking] = useState(false);
  const [notice, setNotice] = useState<{ text: string; error?: boolean }>();

  const trimmed = value.trim();
  const kind = KINDS.find((k) => k.value === choice)!;

  const findRuns = (k: Exclude<IdKind, "workflowId">, text?: string) => {
    onFindRuns(k, trimmed);
    setValue("");
    setNotice(text ? { text } : undefined);
  };

  const lookUp = async () => {
    setChecking(true);
    try {
      await fetchWithContext(
        `/workflow/${encodeURIComponent(trimmed)}?includeTasks=false`,
        fetchContext,
        { headers: authHeaders },
      );
      onOpenExecution(trimmed);
    } catch (err: unknown) {
      if ((err as Response)?.status === 404) {
        findRuns(
          "correlationId",
          `No run has workflow ID ${trimmed}, so it was added as a correlation ID filter.`,
        );
      } else {
        setNotice({
          text: "Couldn't check this ID with the server. Pick its type from the menu in the field and try again.",
          error: true,
        });
      }
    } finally {
      setChecking(false);
    }
  };

  const submit = () => {
    if (!trimmed || checking) return;
    const refused = choice !== "workflowId" && unsearchableReason(trimmed);
    if (refused) {
      setNotice({ text: refused, error: true });
      return;
    }
    if (choice === "auto") lookUp();
    else if (choice === "workflowId") onOpenExecution(trimmed);
    else findRuns(choice);
  };

  const goLabel =
    choice === "auto"
      ? "Look up ID"
      : choice === "workflowId"
        ? "Open run"
        : "Find runs";

  return (
    <Box
      component="form"
      role="search"
      aria-label="Jump to a run by ID"
      onSubmit={(e) => {
        e.preventDefault();
        submit();
      }}
      sx={{ flex: "1 1 340px", minWidth: 0, ...compactFields }}
    >
      <ConductorInput
        id="jump-to-run-input"
        label="Jump to run"
        placeholder="Paste a run ID"
        value={value}
        onTextInputChange={(v) => {
          setValue(v);
          setNotice(undefined);
        }}
        size="small"
        fullWidth
        autoComplete="off"
        inputProps={{
          spellCheck: false,
          "aria-describedby": notice ? "jump-to-run-hint" : undefined,
        }}
        InputProps={{
          endAdornment: (
            <InputAdornment position="end" sx={{ gap: 0.5, mr: -0.5 }}>
              <ButtonBase
                id="jump-to-run-kind"
                aria-haspopup="menu"
                aria-expanded={Boolean(menuAnchor)}
                aria-label={`ID type: ${kind.label}`}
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
                {kind.label}
                <ExpandMoreIcon sx={{ fontSize: 16 }} />
              </ButtonBase>
              <Tooltip title={goLabel}>
                <span>
                  <IconButton
                    id="jump-to-run-btn"
                    type="submit"
                    size="small"
                    aria-label={goLabel}
                    disabled={!trimmed || checking}
                    sx={{ width: 28, height: 28, color: colors.blueLightMode }}
                  >
                    {checking ? (
                      <CircularProgress size={14} color="inherit" />
                    ) : (
                      <ArrowForwardIcon sx={{ fontSize: 18 }} />
                    )}
                  </IconButton>
                </span>
              </Tooltip>
            </InputAdornment>
          ),
        }}
      />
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
            selected={k.value === choice}
            onClick={() => {
              setChoice(k.value);
              setNotice(undefined);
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
      {notice && (
        <MuiTypography
          id="jump-to-run-hint"
          aria-live="polite"
          sx={{
            mt: 1,
            ml: 2,
            fontSize: 12,
            color: notice.error ? colors.red05 : colors.gray06,
          }}
        >
          {notice.text}
        </MuiTypography>
      )}
    </Box>
  );
}
