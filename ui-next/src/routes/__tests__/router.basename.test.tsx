import { afterEach, describe, expect, it, vi } from "vitest";

const { createBrowserRouter } = vi.hoisted(() => ({
  createBrowserRouter: vi.fn(() => ({ type: "BrowserRouter" })),
}));

vi.mock("react-router", () => ({ createBrowserRouter }));
vi.mock("../routes", () => ({ getRoutes: () => [{ path: "/" }] }));

async function loadRouter(baseUrl: string) {
  vi.resetModules();
  vi.stubEnv("BASE_URL", baseUrl);
  await import("../router");
}

describe("router basename", () => {
  afterEach(() => {
    vi.unstubAllEnvs();
  });

  it("uses no basename for the default root deployment", async () => {
    await loadRouter("/");

    expect(createBrowserRouter).toHaveBeenLastCalledWith(
      [{ path: "/" }],
      expect.objectContaining({ basename: undefined }),
    );
  });

  it("passes the normalized base path as basename", async () => {
    await loadRouter("/conductor/");

    expect(createBrowserRouter).toHaveBeenLastCalledWith(
      [{ path: "/" }],
      expect.objectContaining({ basename: "/conductor" }),
    );
  });

  it("passes a nested prefix unchanged", async () => {
    await loadRouter("/apps/conductor/");

    expect(createBrowserRouter).toHaveBeenLastCalledWith(
      [{ path: "/" }],
      expect.objectContaining({ basename: "/apps/conductor" }),
    );
  });
});
