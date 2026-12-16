/**
 * The other half of the quick search contract: the page has to hand the box's
 * text to the hook as freeText. Sent as a name filter it searches names only,
 * so a tag search came back empty while a name search still worked (CUST-95).
 *
 * useGetSchedulerDefinitions.test.ts covers what the hook then puts on the wire.
 */
import "@testing-library/jest-dom";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { Provider as ThemeProvider } from "theme/material/provider";
import { useGetSchedulerDefinitionsWithPagination } from "utils/hooks/useGetSchedulerDefinitions";
import ScheduleDefinitions from "../Schedules";

vi.mock("utils/hooks/useGetSchedulerDefinitions", () => ({
  useGetSchedulerDefinitionsWithPagination: vi.fn(() => ({
    data: { results: [], totalHits: 0 },
    isFetching: false,
    refetch: vi.fn(),
  })),
}));

// The package resolves its own react-router copy, which MemoryRouter can't reach.
vi.mock("react-router-use-location-state", async () => {
  const { useState } = await import("react");
  return {
    useQueryState: (_key: string, initial: unknown) => useState(initial),
  };
});

vi.mock("components/features/auth", () => ({
  useAuth: () => ({ isTrialExpired: false }),
}));

vi.mock("utils/query", async (importOriginal) => ({
  ...(await importOriginal<typeof import("utils/query")>()),
  useAction: () => ({ mutate: vi.fn(), isLoading: false }),
  useActionWithPath: () => ({ mutate: vi.fn(), isLoading: false }),
}));

const search = (text: string) => {
  render(
    <ThemeProvider>
      <MemoryRouter>
        <ScheduleDefinitions />
      </MemoryRouter>
    </ThemeProvider>,
  );
  fireEvent.change(screen.getByLabelText(/quick search/i), {
    target: { value: text },
  });
};

describe("Schedules quick search", () => {
  it("searches a tag as free text rather than as a schedule name", async () => {
    search("Environment:STAGE");

    // The box is debounced by 250ms.
    await waitFor(() =>
      expect(useGetSchedulerDefinitionsWithPagination).toHaveBeenLastCalledWith(
        expect.objectContaining({ freeText: "Environment:STAGE" }),
      ),
    );
    expect(
      useGetSchedulerDefinitionsWithPagination,
    ).not.toHaveBeenLastCalledWith(
      expect.objectContaining({ name: "Environment:STAGE" }),
    );
  });
});
