import { jakatraPathToPropertyPath } from "./helpers";

describe("jakatraPathToPropertyPath", () => {
  it("no longer contains the self-identity replace of /^.*?tasks/ with 'tasks' (js/identity-replacement)", () => {
    expect(jakatraPathToPropertyPath.toString()).not.toMatch(
      /replace\([^)]*\/\^\.\*\?tasks\/[^)]*"tasks"/,
    );
  });

  it("strips the prefix before tasks and the list element marker", () => {
    expect(
      jakatraPathToPropertyPath(
        "update.workflowDefs[0].tasks[0].inputParameters",
      ),
    ).toBe("[0].inputParameters");
  });

  it("strips the list element marker from a nested task path", () => {
    expect(jakatraPathToPropertyPath("x.tasks[2]<list element>.name")).toBe(
      "[2].name",
    );
  });

  it("returns an empty string for an undefined path", () => {
    expect(jakatraPathToPropertyPath(undefined)).toBe("");
  });
});
