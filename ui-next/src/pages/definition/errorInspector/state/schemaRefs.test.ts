import { schemasByType } from "types";
import { workflowDefinitionSchemaWithDepsAjv } from "types/SchemasAjv";
import { createMainValidator, findTaskError } from "./schemaValidator";
import { ErrorIds } from "./types";

// The workflow validator loads a set of schemas that point at each other with
// relative ids like `$ref: "/properties/tasks/properties/name"`. ajv resolves
// those with fast-uri (forced from v3 to v4 in Oct 2026, #1712). If
// resolution breaks, ajv.getSchema(...) returns undefined for a task type and
// validating that task throws. These tests reach every schema by its $id.
describe("workflow schema references", () => {
  it("gives every schema in the set a unique relative $id", () => {
    const ids = workflowDefinitionSchemaWithDepsAjv.map(
      (s: { $id?: string }) => s.$id,
    );
    expect(
      ids.every((id) => typeof id === "string" && id.startsWith("/")),
    ).toBe(true);
    expect(new Set(ids).size).toBe(ids.length);
  });

  it.each(Object.keys(schemasByType))(
    "resolves and runs the %s task schema",
    (type) => {
      // Only checks that the schema resolves and runs. Some types (e.g.
      // MCP_REMOTE) map to genericSchema, whose type enum doesn't list them,
      // so they report UNKNOWN_TASK_TYPE; computeWorkflowErrors filters that.
      expect(() =>
        findTaskError({
          type,
          name: "task_name",
          taskReferenceName: "task_ref",
        } as never),
      ).not.toThrow();
    },
  );

  it("validates a known task type against its own schema", () => {
    const errors = findTaskError({
      type: "SIMPLE",
      name: "task_name",
      taskReferenceName: "task_ref",
    } as never);
    expect(errors.map((e) => e.id)).not.toContain(ErrorIds.UNKNOWN_TASK_TYPE);
  });

  it("resolves the workflow schema and its nested task $refs", () => {
    expect(() =>
      createMainValidator({
        name: "wf",
        tasks: [
          { type: "SIMPLE", name: "a", taskReferenceName: "a" },
          { type: "WAIT", name: "b", taskReferenceName: "b" },
        ],
      } as never),
    ).not.toThrow();
  });

  it("applies a referenced sub-schema to a nested task", () => {
    const validator = createMainValidator({
      name: "wf",
      tasks: [{ type: "SIMPLE", name: "bad name!", taskReferenceName: "a" }],
    } as never);
    expect(validator).not.toBeNull();
    expect(
      validator.errors.some((e: { instancePath: string }) =>
        e.instancePath.startsWith("/tasks/0"),
      ),
    ).toBe(true);
  });
});
