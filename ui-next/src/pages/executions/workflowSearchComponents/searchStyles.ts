/**
 * ConductorInput pads 14px above the text to make room for a label inside the
 * box, which renders fields at 42px. In this search the label sits on the
 * outline, so the text fields drop to the 36px control height (DESIGN.md) and
 * line up with the buttons and date pickers beside them. Apply to a container;
 * it reaches the text fields, selects and autocompletes inside it.
 */
export const compactFields = {
  "& .MuiInputBase-root": {
    minHeight: 36,
    paddingTop: 0,
    paddingBottom: 0,
  },
  "& .MuiInputBase-input, & .MuiSelect-select": {
    paddingTop: "8px !important",
    paddingBottom: "8px !important",
    height: 20,
    minHeight: "unset",
    lineHeight: "20px",
    boxSizing: "content-box",
  },
  // Autocompletes pad the outer box rather than the input, so chips sit
  // inside it: 4px + 28px row + 4px keeps the empty field at 36px.
  "& .MuiAutocomplete-inputRoot.MuiInputBase-root": {
    padding: "4px 36px 4px 8px !important",
  },
  "& .MuiAutocomplete-inputRoot .MuiInputBase-input": {
    paddingTop: "4px !important",
    paddingBottom: "4px !important",
  },
} as const;
