import { useState } from "react";
import type { ControlProps } from "@jsonforms/core";
import { withJsonFormsControlProps } from "@jsonforms/react";
import { ConductorAutoComplete } from "components/ui/inputs";

function SuggestedStringControl({
  data,
  description,
  enabled,
  errors,
  handleChange,
  id,
  label,
  path,
  required,
  schema,
  visible,
}: ControlProps) {
  const [focused, setFocused] = useState(false);
  if (!visible) return null;
  const suggestions = schema.anyOf?.find((branch) => branch.enum)?.enum ?? [];
  const value = typeof data === "string" ? data : "";
  return (
    <ConductorAutoComplete
      id={id}
      fullWidth
      freeSolo
      autoComplete={false}
      forcePopupIcon
      openOnFocus
      label={label}
      required={required}
      disabled={!enabled}
      error={Boolean(errors)}
      helperText={errors || (focused ? description : undefined)}
      conductorInputProps={{
        sx: {
          backgroundColor: "transparent",
          fontSize: "inherit",
          "& .MuiFormHelperText-root:not(.Mui-error, .Mui-disabled)": {
            color: "label.text",
          },
        },
      }}
      onFocus={() => setFocused(true)}
      onBlur={(event) => {
        setFocused(false);
        // Arrow keys preview suggestions. Only Enter or a click selects one.
        if (
          event.target instanceof HTMLInputElement &&
          event.target.value !== value
        ) {
          handleChange(path, event.target.value || undefined);
        }
      }}
      options={suggestions}
      value={value || null}
      onChange={(_, next) => handleChange(path, next || undefined)}
    />
  );
}

const SuggestedStringRenderer = withJsonFormsControlProps(
  SuggestedStringControl,
);
export default SuggestedStringRenderer;
