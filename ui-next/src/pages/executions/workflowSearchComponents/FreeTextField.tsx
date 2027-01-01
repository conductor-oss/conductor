import ConductorInput from "components/ui/inputs/ConductorInput";
import { useEffect, useState } from "react";
import { FieldTooltip } from "./FieldTooltip";

export interface FreeTextFieldProps {
  id: string;
  value: string;
  onCommit: (value: string) => void;
}

const HELP =
  "Searches the contents of each run: inputs, outputs and failure reasons. To find a workflow by name, use Workflow name.";

/**
 * Free text is sent to the index as its own search (a query_string on
 * Elasticsearch/OpenSearch, full-text on Postgres), so it is applied on Enter
 * or when the field loses focus, not on every keystroke. It matches what is
 * inside a run, not the workflow name, so the field says so on focus, until
 * the user starts typing or submits.
 */
export function FreeTextField({ id, value, onCommit }: FreeTextFieldProps) {
  const [draft, setDraft] = useState(value);
  const [showHelp, setShowHelp] = useState(false);
  useEffect(() => setDraft(value), [value]);

  const commit = (next: string) => {
    if (next.trim() !== value) onCommit(next.trim());
  };

  return (
    <FieldTooltip text={HELP} open={showHelp} describedById={`${id}-help`}>
      <ConductorInput
        id={id}
        label="Free text"
        placeholder="Words in inputs, outputs or errors"
        value={draft}
        onTextInputChange={(v) => {
          setDraft(v);
          setShowHelp(false);
          if (v === "") commit("");
        }}
        onFocus={() => setShowHelp(true)}
        onBlur={() => {
          setShowHelp(false);
          commit(draft);
        }}
        onKeyDown={(e) => {
          if (e.key === "Enter") {
            setShowHelp(false);
            commit(draft);
          }
        }}
        inputProps={{ "aria-describedby": `${id}-help` }}
        showClearButton
        fullWidth
        size="small"
        autoComplete="off"
        sx={{ flex: "1 1 220px", minWidth: 180 }}
      />
    </FieldTooltip>
  );
}
