import { describe, expect, it } from "vitest";

import { normalizeBasePath, withBasePath } from "../basePath";

describe("base path normalization", () => {
  it("treats empty, root and dot paths as the root deployment", () => {
    expect(normalizeBasePath()).toBe("/");
    expect(normalizeBasePath("")).toBe("/");
    expect(normalizeBasePath("/")).toBe("/");
    expect(normalizeBasePath("./")).toBe("/");
  });

  it("normalizes a configured prefix to a leading slash without a trailing slash", () => {
    expect(normalizeBasePath("conductor")).toBe("/conductor");
    expect(normalizeBasePath("/conductor/")).toBe("/conductor");
    expect(normalizeBasePath("//conductor//ui//")).toBe("/conductor/ui");
  });

  it("drops query strings and fragments from a configured base path", () => {
    expect(normalizeBasePath("/conductor/?theme=dark#top")).toBe("/conductor");
  });

  it("rejects absolute URLs, backslashes and traversal segments", () => {
    expect(normalizeBasePath("https://example.com/conductor")).toBe("/");
    expect(normalizeBasePath("//cdn.example.com/conductor")).toBe("/");
    expect(normalizeBasePath("/conductor\\..\\secret")).toBe("/");
    expect(normalizeBasePath("/conductor/../secret")).toBe("/");
    expect(normalizeBasePath("/conductor/%2e%2e/secret")).toBe("/");
  });
});

describe("withBasePath", () => {
  it("leaves paths unchanged for the default root deployment", () => {
    expect(withBasePath("/execution/abc", "/")).toBe("/execution/abc");
    expect(withBasePath("/execution/abc?tab=1#top", "/")).toBe(
      "/execution/abc?tab=1#top",
    );
  });

  it("prefixes internal paths under a configured base path", () => {
    expect(withBasePath("/execution/abc", "/conductor/")).toBe(
      "/conductor/execution/abc",
    );
    expect(withBasePath("execution/abc", "/conductor")).toBe(
      "/conductor/execution/abc",
    );
  });

  it("preserves query strings and fragments", () => {
    expect(
      withBasePath("/executions?status=RUNNING&page=2#results", "/conductor/"),
    ).toBe("/conductor/executions?status=RUNNING&page=2#results");
    expect(withBasePath("/conductor/executions?q=a/b#x", "/conductor")).toBe(
      "/conductor/executions?q=a/b#x",
    );
  });

  it("does not duplicate an already prefixed path", () => {
    expect(withBasePath("/conductor/executions", "/conductor")).toBe(
      "/conductor/executions",
    );
    expect(withBasePath("/conductor/executions", "/conductor/")).toBe(
      "/conductor/executions",
    );
    expect(withBasePath("/conductor", "/conductor")).toBe("/conductor");
  });

  it("collapses duplicate slashes", () => {
    expect(withBasePath("//conductor//execution//abc", "/conductor")).toBe(
      "/conductor/execution/abc",
    );
    expect(withBasePath("/execution//abc", "/")).toBe("/execution/abc");
  });

  it("normalizes trailing slashes without losing the prefix", () => {
    expect(withBasePath("/", "/conductor")).toBe("/conductor/");
    expect(withBasePath("/conductor/", "/conductor")).toBe("/conductor/");
    expect(withBasePath("/conductor//", "/conductor/")).toBe("/conductor/");
    expect(withBasePath("/execution/", "/conductor")).toBe(
      "/conductor/execution/",
    );
  });

  it("leaves external, data, protocol-relative and fragment-only URLs alone", () => {
    const untouched = [
      "https://example.com/path",
      "http://example.com/path",
      "//cdn.example.com/icon.svg",
      "data:image/png;base64,AAAA",
      "mailto:help@example.com",
      "#section",
    ];
    untouched.forEach((url) => {
      expect(withBasePath(url, "/conductor")).toBe(url);
    });
  });

  it("neutralizes traversal segments without escaping the base path", () => {
    expect(withBasePath("/conductor/../secret", "/conductor")).toBe(
      "/conductor/",
    );
    expect(withBasePath("../secret?q=1", "/conductor")).toBe("/conductor/?q=1");
  });

  it("keeps the API path separate from the UI base path", () => {
    // The UI prefix must not leak into API requests by default.
    expect(withBasePath("/api/workflow", "/conductor")).toBe(
      "/conductor/api/workflow",
    );
    // An explicitly configured API base is independent of the UI base.
    expect(withBasePath("/api/workflow", "/gateway")).toBe(
      "/gateway/api/workflow",
    );
  });
});
