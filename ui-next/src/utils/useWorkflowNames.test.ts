import { renderHook } from "@testing-library/react";
import { useWorkflowNames } from "./query";

const useQuery = vi.hoisted(() => vi.fn());

vi.mock("react-query", async (importOriginal) => ({
  ...(await importOriginal<typeof import("react-query")>()),
  useQuery: (...args: unknown[]) => useQuery(...args),
}));

vi.mock("react-router", () => ({
  useNavigate: () => vi.fn(),
  useLocation: () => ({ pathname: "/" }),
}));

vi.mock("plugins/fetch", () => ({
  fetchWithContext: vi.fn(),
  useFetchContext: () => ({ stack: "default", ready: true }),
}));

describe("useWorkflowNames", () => {
  beforeEach(() => useQuery.mockReset());

  it("asks /metadata/workflow/names, not every workflow definition", () => {
    useQuery.mockReturnValue({ data: ["a_wf", "b_wf"] });

    const { result } = renderHook(() => useWorkflowNames());

    expect(useQuery).toHaveBeenCalledTimes(1);
    expect(useQuery.mock.calls[0][0]).toEqual([
      "default",
      "/metadata/workflow/names",
    ]);
    expect(result.current).toEqual(["a_wf", "b_wf"]);
  });

  it("returns a copy, so sorting the result leaves the cached list alone", () => {
    const cached = ["b_wf", "a_wf"];
    useQuery.mockReturnValue({ data: cached });

    const { result } = renderHook(() => useWorkflowNames());
    result.current.sort();

    expect(cached).toEqual(["b_wf", "a_wf"]);
  });

  it("passes query options through, e.g. lazy fetching", () => {
    useQuery.mockReturnValue({ data: undefined });

    const { result } = renderHook(() => useWorkflowNames({ enabled: false }));

    expect(useQuery.mock.calls[0][2]).toEqual(
      expect.objectContaining({ enabled: false }),
    );
    expect(result.current).toEqual([]);
  });

  it("returns an empty list when the response is not a list", () => {
    useQuery.mockReturnValue({ data: { unexpected: true } });

    const { result } = renderHook(() => useWorkflowNames());

    expect(result.current).toEqual([]);
  });
});
