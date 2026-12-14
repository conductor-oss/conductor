import { v4 as uuidv4 } from "uuid";

// uuid went from v8 to v11 in Oct 2026 (#1712). The app imports
// `{ v4 as uuidv4 } from "uuid"` to give run-history entries an id
// (RunWorkflow.tsx, RunAgent.tsx, definition/RunWorkflow/state/services.ts).
// RunAgent.test.tsx mocks uuid, so this is the only test that exercises the
// real package. If it fails after a uuid upgrade, the export or its output
// changed.
describe("uuid v4 (real package, not mocked)", () => {
  const V4 =
    /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

  it("is exported as a named function", () => {
    expect(typeof uuidv4).toBe("function");
  });

  it("returns an RFC 4122 version-4 string", () => {
    const id = uuidv4();
    expect(typeof id).toBe("string");
    expect(id).toMatch(V4);
  });

  it("returns a unique id on every call", () => {
    const ids = new Set(Array.from({ length: 1000 }, () => uuidv4()));
    expect(ids.size).toBe(1000);
  });

  it("survives a JSON round trip, as run history in localStorage does", () => {
    const item = { id: uuidv4(), executionLink: "abc", executionTime: 1 };
    expect(JSON.parse(JSON.stringify(item))).toEqual(item);
  });
});
