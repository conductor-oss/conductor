import { isJSONSchemaValid } from "utils/jsonSchema";

// isJSONSchemaValid runs ajv.validateSchema, which parses `$id`, `$ref` and
// `$schema` URIs with fast-uri (forced from v3 to v4 in Oct 2026, #1712).
describe("isJSONSchemaValid", () => {
  it("returns false for a missing schema", () => {
    expect(isJSONSchemaValid(undefined)).toBe(false);
  });

  it("accepts a plain draft-07 schema", () => {
    expect(
      isJSONSchemaValid({
        type: "object",
        properties: { name: { type: "string" } },
        required: ["name"],
      }),
    ).toBe(true);
  });

  it("accepts absolute, relative and fragment $id / $ref URIs", () => {
    expect(
      isJSONSchemaValid({
        $schema: "http://json-schema.org/draft-07/schema#",
        $id: "https://example.com/schemas/order.json",
        definitions: {
          address: {
            $id: "#address",
            type: "object",
            properties: { city: { type: "string" } },
          },
        },
        type: "object",
        properties: {
          shipping: { $ref: "#/definitions/address" },
          billing: { $ref: "#address" },
          customer: { $ref: "customer.json" },
          site: { type: "string", format: "uri" },
          path: { type: "string", format: "uri-reference" },
        },
      } as never),
    ).toBe(true);
  });

  it("returns an error message for an invalid schema", () => {
    const result = isJSONSchemaValid({ type: "not-a-type" } as never);
    expect(typeof result).toBe("string");
    expect(result).toMatch(/schema is invalid/);
  });

  it("returns an error message for a malformed $id", () => {
    const result = isJSONSchemaValid({ $id: 42, type: "object" } as never);
    expect(typeof result).toBe("string");
  });
});
