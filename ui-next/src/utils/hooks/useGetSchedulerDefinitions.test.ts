/**
 * Quick search on Definitions > Scheduler has to find schedules by tag, and
 * freeText is the only parameter that matches tags -- "name" (enterprise) and
 * "scheduleName" (OSS) are name-only LIKE filters. Sending the search text as a
 * name filter returned 200 with no results for a tag search, while still
 * finding anything whose name happened to contain the text, which is what made
 * it look half-working (CUST-95).
 *
 * The two backends implement different halves, so both parameters go out and
 * each side ignores the one it does not bind. Dropping either breaks a backend:
 * without freeText the enterprise UI cannot search tags, and without
 * scheduleName the OSS UI stops filtering altogether, since no OSS scheduler
 * DAO reads freeText.
 *
 * That regressed twice. Nothing covered the query string this hook builds: the
 * page-level test mocks the hook itself, so it stayed green through both. This
 * covers the hook's half of the contract.
 */
import { renderHook } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  type SchedulerSearchParams,
  useGetSchedulerDefinitionsWithPagination,
} from "./useGetSchedulerDefinitions";

const useQuery = vi.hoisted(() => vi.fn());
const fetchWithContext = vi.hoisted(() => vi.fn());

vi.mock("react-query", async (importOriginal) => ({
  ...(await importOriginal<typeof import("react-query")>()),
  useQuery: (...args: unknown[]) => useQuery(...args),
}));

vi.mock("plugins/fetch", () => ({
  fetchWithContext: (...args: unknown[]) => fetchWithContext(...args),
  useFetchContext: () => ({ stack: "default", ready: true }),
}));

vi.mock("utils/query", () => ({
  STALE_TIME_SEARCH: 60_000,
  useAuthHeaders: () => ({}),
}));

/** The query the hook would actually send for these params. */
const query = (searchParams: SchedulerSearchParams) => {
  useQuery.mockReturnValue({ data: undefined });
  renderHook(() => useGetSchedulerDefinitionsWithPagination(searchParams));

  const fetcher = useQuery.mock.calls.at(-1)![1] as () => unknown;
  fetcher();

  const path = String(fetchWithContext.mock.calls.at(-1)![0]);
  return new URLSearchParams(path.slice(path.indexOf("?") + 1));
};

describe("scheduler definitions search", () => {
  beforeEach(() => {
    useQuery.mockReset();
    fetchWithContext.mockReset();
  });

  it("sends the quick search text as freeText, so tags are matched", () => {
    expect(query({ freeText: "Environment:STAGE" }).get("freeText")).toBe(
      "Environment:STAGE",
    );
  });

  it("sends no enterprise name filter alongside it", () => {
    // The enterprise DAO ANDs its clauses, so a "name" filter here would
    // exclude every schedule that matches only on its tag -- the bug itself.
    expect(query({ freeText: "Environment:STAGE" }).has("name")).toBe(false);
  });

  it("still sends scheduleName, the only filter the OSS backend implements", () => {
    // OSS binds scheduleName and ignores freeText in every DAO. Enterprise is
    // the mirror image and ignores scheduleName, so this is safe on both.
    expect(query({ freeText: "Environment:STAGE" }).get("scheduleName")).toBe(
      "Environment:STAGE",
    );
  });

  it("omits freeText when the search box is empty", () => {
    // The endpoints default freeText to "*" and skip the clause; sending an
    // empty value would be a filter on "".
    const sent = query({ start: 0, size: 15 });

    expect(sent.has("freeText")).toBe(false);
    expect(sent.has("scheduleName")).toBe(false);
    expect(sent.get("start")).toBe("0");
    expect(sent.get("size")).toBe("15");
  });

  it("keeps the other filters working beside it", () => {
    const sent = query({
      start: 30,
      size: 15,
      sort: "name:ASC",
      workflowName: "daily_report",
      paused: true,
      freeText: "STAGE",
    });

    expect(Object.fromEntries(sent)).toEqual({
      start: "30",
      size: "15",
      sort: "name:ASC",
      workflowName: "daily_report",
      paused: "true",
      freeText: "STAGE",
      scheduleName: "STAGE",
    });
  });

  it("defaults the page when the caller gives none", () => {
    const sent = query({ freeText: "STAGE" });

    expect(sent.get("start")).toBe("0");
    expect(sent.get("size")).toBe("100");
  });
});
