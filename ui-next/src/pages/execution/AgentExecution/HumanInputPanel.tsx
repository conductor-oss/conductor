/**
 * HumanInputPanel — shown while an agent execution waits on a HUMAN task.
 *
 * The task's response_schema says which answer the agent expects:
 *   - `selected` — pick the next agent (MANUAL strategy)
 *   - `approved` — approve or reject (tool approval, guardrail review)
 *   - `response` — free text, alone or next to `approved`
 *
 * Answers go to the embedded Conductor-Agents REST API (conductor-agentspan module,
 * gated by conductor.integrations.ai.enabled): /api/agent/:id/respond.
 */

import { useCallback, useState } from "react";
import {
  Alert,
  Box,
  Button,
  CircularProgress,
  MenuItem,
  Select,
  TextField,
  Typography,
} from "@mui/material";
import { CheckCircle, XCircle, CaretDown } from "@phosphor-icons/react";
import { ExecutionTask } from "types/Execution";

interface HumanInputPanelProps {
  executionId: string;
  /** The HUMAN task in progress. Key the panel by its taskId: each task is a new question. */
  task: ExecutionTask;
  /** List of sub-agent names for MANUAL strategy selection */
  subAgentNames?: string[];
}

type AnswerFields = Record<string, { enum?: string[] } | undefined>;

/** The fields the agent accepts. Without a schema, assume a plain approval. */
function answerFields(task: ExecutionTask): AnswerFields {
  const schema = task.inputData?.response_schema as
    | { properties?: AnswerFields }
    | undefined;
  return schema?.properties ?? { approved: {} };
}

/** What the person is asked about: the prompt, the parameters or the pending tool calls. */
function requestDetails(task: ExecutionTask): string | undefined {
  const input: Record<string, unknown> = task.inputData ?? {};
  if (typeof input._prompt === "string" && input._prompt) return input._prompt;
  for (const value of [input.parameters, input.tool_calls]) {
    if (value && typeof value === "object" && Object.keys(value).length > 0) {
      return JSON.stringify(value, null, 2);
    }
  }
  return undefined;
}

async function callRespond(
  executionId: string,
  body: Record<string, unknown>,
): Promise<void> {
  const res = await fetch(`/api/agent/${executionId}/respond`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const text = await res.text().catch(() => "");
    throw new Error(`respond failed (${res.status}): ${text}`);
  }
}

// ─── Approval form ────────────────────────────────────────────────────────────

function ApprovalForm({
  executionId,
  onDone,
}: {
  executionId: string;
  onDone: () => void;
}) {
  const [rejectReason, setRejectReason] = useState("");
  const [showRejectInput, setShowRejectInput] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const approve = useCallback(async () => {
    setSubmitting(true);
    setError(null);
    try {
      await callRespond(executionId, { approved: true });
      onDone();
    } catch (err) {
      setError(String(err));
    } finally {
      setSubmitting(false);
    }
  }, [executionId, onDone]);

  const reject = useCallback(async () => {
    setSubmitting(true);
    setError(null);
    try {
      await callRespond(executionId, {
        approved: false,
        reason: rejectReason || undefined,
      });
      onDone();
    } catch (err) {
      setError(String(err));
    } finally {
      setSubmitting(false);
    }
  }, [executionId, rejectReason, onDone]);

  return (
    <Box>
      {/* Reject reason input (conditional) */}
      {showRejectInput && (
        <TextField
          size="small"
          fullWidth
          placeholder="Rejection reason (optional)"
          value={rejectReason}
          onChange={(e) => setRejectReason(e.target.value)}
          sx={{ mb: 1, fontSize: "0.8rem" }}
          inputProps={{ style: { fontSize: "0.8rem" } }}
        />
      )}

      {/* Buttons */}
      <Box sx={{ display: "flex", gap: 1 }}>
        <Button
          variant="contained"
          size="small"
          color="success"
          startIcon={
            submitting ? (
              <CircularProgress size={12} color="inherit" />
            ) : (
              <CheckCircle size={14} />
            )
          }
          onClick={approve}
          disabled={submitting}
          sx={{ fontSize: "0.75rem", textTransform: "none" }}
        >
          Approve
        </Button>
        {showRejectInput ? (
          <Button
            variant="contained"
            size="small"
            color="error"
            startIcon={
              submitting ? (
                <CircularProgress size={12} color="inherit" />
              ) : (
                <XCircle size={14} />
              )
            }
            onClick={reject}
            disabled={submitting}
            sx={{ fontSize: "0.75rem", textTransform: "none" }}
          >
            Confirm Reject
          </Button>
        ) : (
          <Button
            variant="outlined"
            size="small"
            color="error"
            startIcon={<XCircle size={14} />}
            onClick={() => setShowRejectInput(true)}
            disabled={submitting}
            sx={{ fontSize: "0.75rem", textTransform: "none" }}
          >
            Reject
          </Button>
        )}
      </Box>

      {error && (
        <Alert severity="error" sx={{ mt: 1, fontSize: "0.75rem", py: 0.25 }}>
          {error}
        </Alert>
      )}
    </Box>
  );
}

// ─── Free-text answer form ────────────────────────────────────────────────────

function AnswerForm({
  executionId,
  onDone,
}: {
  executionId: string;
  onDone: () => void;
}) {
  const [answer, setAnswer] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const send = useCallback(async () => {
    setSubmitting(true);
    setError(null);
    try {
      await callRespond(executionId, { response: answer });
      onDone();
    } catch (err) {
      setError(String(err));
    } finally {
      setSubmitting(false);
    }
  }, [executionId, answer, onDone]);

  return (
    <Box>
      <Box sx={{ display: "flex", gap: 1, alignItems: "flex-start" }}>
        <TextField
          size="small"
          fullWidth
          multiline
          placeholder="Type an answer"
          value={answer}
          onChange={(e) => setAnswer(e.target.value)}
          inputProps={{ "aria-label": "Answer", style: { fontSize: "0.8rem" } }}
        />
        <Button
          variant="contained"
          size="small"
          onClick={send}
          disabled={submitting || !answer.trim()}
          sx={{ fontSize: "0.75rem", textTransform: "none", flexShrink: 0 }}
        >
          Send answer
        </Button>
      </Box>
      {error && (
        <Alert severity="error" sx={{ mt: 1, fontSize: "0.75rem", py: 0.25 }}>
          {error}
        </Alert>
      )}
    </Box>
  );
}

// ─── Manual agent selection form ──────────────────────────────────────────────

function AgentSelectionForm({
  executionId,
  subAgentNames,
  onDone,
}: {
  executionId: string;
  subAgentNames: string[];
  onDone: () => void;
}) {
  const [selected, setSelected] = useState<string>(subAgentNames[0] ?? "0");
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const confirm = useCallback(async () => {
    setSubmitting(true);
    setError(null);
    try {
      await callRespond(executionId, { selected });
      onDone();
    } catch (err) {
      setError(String(err));
    } finally {
      setSubmitting(false);
    }
  }, [executionId, selected, onDone]);

  return (
    <Box>
      <Typography sx={{ fontSize: "0.8rem", mb: 1, color: "text.secondary" }}>
        Select the next agent to run:
      </Typography>
      <Box sx={{ display: "flex", gap: 1, alignItems: "center" }}>
        <Select
          size="small"
          value={selected}
          onChange={(e) => setSelected(e.target.value)}
          sx={{ fontSize: "0.8rem", minWidth: 180 }}
          IconComponent={CaretDown}
        >
          {subAgentNames.map((name) => (
            <MenuItem key={name} value={name} sx={{ fontSize: "0.8rem" }}>
              {name}
            </MenuItem>
          ))}
        </Select>
        <Button
          variant="contained"
          size="small"
          color="primary"
          onClick={confirm}
          disabled={submitting || !selected}
          startIcon={
            submitting ? (
              <CircularProgress size={12} color="inherit" />
            ) : undefined
          }
          sx={{ fontSize: "0.75rem", textTransform: "none" }}
        >
          Run selected agent
        </Button>
      </Box>
      {error && (
        <Alert severity="error" sx={{ mt: 1, fontSize: "0.75rem", py: 0.25 }}>
          {error}
        </Alert>
      )}
    </Box>
  );
}

// ─── Panel wrapper ────────────────────────────────────────────────────────────

export function HumanInputPanel({
  executionId,
  task,
  subAgentNames = [],
}: HumanInputPanelProps) {
  const [dismissed, setDismissed] = useState(false);

  if (dismissed) return null;

  const onDone = () => setDismissed(true);
  const fields = answerFields(task);
  const agentNames = fields.selected?.enum ?? subAgentNames;
  const toolName = task.inputData?.tool_name as string | undefined;
  const details = requestDetails(task);

  return (
    <Box
      sx={{
        px: 2,
        py: 1.5,
        borderBottom: "2px solid",
        borderColor: "#f59e0b",
        backgroundColor: "#fffbeb",
        flexShrink: 0,
      }}
    >
      <Box sx={{ display: "flex", alignItems: "flex-start", gap: 1.5 }}>
        {/* Status indicator dot */}
        <Box
          sx={{
            width: 8,
            height: 8,
            borderRadius: "50%",
            backgroundColor: "#f59e0b",
            flexShrink: 0,
            mt: 0.75,
            animation: "pulse 1.5s infinite",
            "@keyframes pulse": {
              "0%, 100%": { opacity: 1 },
              "50%": { opacity: 0.4 },
            },
          }}
        />

        <Box sx={{ flex: 1, minWidth: 0 }}>
          <Typography
            sx={{
              fontWeight: 700,
              fontSize: "0.78rem",
              color: "#92400e",
              mb: 0.75,
              textTransform: "uppercase",
              letterSpacing: "0.04em",
            }}
          >
            Waiting for your input
          </Typography>

          {toolName && (
            <Typography sx={{ fontWeight: 700, fontSize: "0.8rem", mb: 0.25 }}>
              {toolName}
            </Typography>
          )}
          {details && (
            <Box
              component="pre"
              sx={{
                m: 0,
                mb: 1.5,
                p: 1,
                backgroundColor: "grey.50",
                border: "1px solid",
                borderColor: "divider",
                borderRadius: 0.5,
                fontSize: "0.72rem",
                fontFamily: "monospace",
                whiteSpace: "pre-wrap",
                wordBreak: "break-word",
                maxHeight: 160,
                overflowY: "auto",
              }}
            >
              {details}
            </Box>
          )}

          <Box sx={{ display: "flex", flexDirection: "column", gap: 1 }}>
            {fields.selected && (
              <AgentSelectionForm
                executionId={executionId}
                subAgentNames={agentNames.length > 0 ? agentNames : ["0"]}
                onDone={onDone}
              />
            )}
            {fields.approved && (
              <ApprovalForm executionId={executionId} onDone={onDone} />
            )}
            {fields.response && (
              <AnswerForm executionId={executionId} onDone={onDone} />
            )}
          </Box>
        </Box>
      </Box>
    </Box>
  );
}

export default HumanInputPanel;
