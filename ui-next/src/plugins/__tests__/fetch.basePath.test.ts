import { afterEach, describe, expect, it, vi } from "vitest";

import { buildApiUrl } from "utils/basePath";

vi.mock("components/providers/messageContext", () => ({
  MessageContext: {},
}));

describe("buildApiUrl", () => {
  it("keeps API requests at the root by default", () => {
    expect(buildApiUrl("/api/workflow")).toBe("/api/workflow");
    expect(buildApiUrl("/api/workflow", "/")).toBe("/api/workflow");
  });

  it("uses an explicitly configured API base", () => {
    expect(buildApiUrl("/api/workflow", "/gateway")).toBe(
      "/gateway/api/workflow",
    );
    expect(buildApiUrl("/api/workflow", "/gateway/")).toBe(
      "/gateway/api/workflow",
    );
  });

  it("does not duplicate an API base already present in the path", () => {
    expect(buildApiUrl("/gateway/api/workflow", "/gateway")).toBe(
      "/gateway/api/workflow",
    );
  });

  it("preserves query strings and rejects traversal", () => {
    expect(buildApiUrl("/api/workflow?size=1", "/gateway")).toBe(
      "/gateway/api/workflow?size=1",
    );
    expect(buildApiUrl("/api/../secret", "/gateway")).toBe("/gateway/");
  });
});

describe("fetchWithContext", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("requests the root-level /api path with no API base configured", async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValue({ ok: true, text: async () => "{}" });
    vi.stubGlobal("fetch", fetchMock);

    const { fetchWithContext } = await import("../fetch");
    await fetchWithContext("workflow", {}, {});

    expect(fetchMock).toHaveBeenCalledWith("/api/workflow", {});
  });
});
