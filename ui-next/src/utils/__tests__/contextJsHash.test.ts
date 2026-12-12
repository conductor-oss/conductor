import { describe, expect, it } from "vitest";

import { injectContextJsHash } from "../../../context-js-hash";

describe("injectContextJsHash", () => {
  it("adds a cache-busting query to the root context.js script", () => {
    const html = '<head><script src="/context.js"></script></head>';
    expect(injectContextJsHash(html, "abc123")).toBe(
      '<head><script src="/context.js?v=abc123"></script></head>',
    );
  });

  it("keeps a configured prefix on the context.js script", () => {
    const html = '<script src="/conductor/context.js"></script>';
    expect(injectContextJsHash(html, "abc123")).toBe(
      '<script src="/conductor/context.js?v=abc123"></script>',
    );
  });

  it("replaces an existing cache-busting query instead of duplicating it", () => {
    const html = '<script src="/conductor/context.js?v=old"></script>';
    expect(injectContextJsHash(html, "new")).toBe(
      '<script src="/conductor/context.js?v=new"></script>',
    );
  });

  it("supports single quotes and additional attributes", () => {
    const html = "<script defer src='/ui/context.js'></script>";
    expect(injectContextJsHash(html, "abc123")).toBe(
      "<script defer src='/ui/context.js?v=abc123'></script>",
    );
  });

  it("does not touch unrelated scripts", () => {
    const html = '<script src="/assets/index.js"></script>';
    expect(injectContextJsHash(html, "abc123")).toBe(html);
  });
});
