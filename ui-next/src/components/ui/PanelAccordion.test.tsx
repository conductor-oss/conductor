import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { PanelAccordion } from "./PanelAccordion";

describe("PanelAccordion", () => {
  it("keeps a header action independent of the expand button", () => {
    render(
      <PanelAccordion
        title="Details"
        headerAction={<input type="checkbox" aria-label="Option" />}
      >
        Content
      </PanelAccordion>,
    );
    const expand = screen.getByRole("button", { name: "Details" });
    const option = screen.getByRole("checkbox", { name: "Option" });
    expect(expand.contains(option)).toBe(false);
    fireEvent.click(option);
    expect(expand.getAttribute("aria-expanded")).toBe("false");
    fireEvent.click(expand);
    expect(expand.getAttribute("aria-expanded")).toBe("true");
    expect((option as HTMLInputElement).checked).toBe(true);
  });
});
