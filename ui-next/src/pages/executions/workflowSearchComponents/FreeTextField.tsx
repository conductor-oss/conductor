import ConductorInput from "components/ui/inputs/ConductorInput";
import { useEffect, useState } from "react";

export interface FreeTextFieldProps {
  id: string;
  value: string;
  onCommit: (value: string) => void;
}

/**
 * Free text is sent to the index as its own search (a query_string on
 * Elasticsearch/OpenSearch, full-text on Postgres), so it is applied on Enter
 * or when the field loses focus, not on every keystroke.
 */
export function FreeTextField({ id, value, onCommit }: FreeTextFieldProps) {
  const [draft, setDraft] = useState(value);
  useEffect(() => setDraft(value), [value]);

  const commit = (next: string) => {
    if (next.trim() !== value) onCommit(next.trim());
  };

  return (
    <ConductorInput
      id={id}
      label="Free text"
      value={draft}
      onTextInputChange={(v) => {
        setDraft(v);
        if (v === "") commit("");
      }}
      onBlur={() => commit(draft)}
      onKeyDown={(e) => {
        if (e.key === "Enter") commit(draft);
      }}
      showClearButton
      fullWidth
      size="small"
      autoComplete="off"
      sx={{ flex: "1 1 140px", minWidth: 140 }}
    />
  );
}
