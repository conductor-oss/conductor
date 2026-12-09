import { TaskDefinitionDto } from "types/TaskDefinition";
import { TaskRetryLogic, TaskTimeoutPolicy } from "./types";
import { validateTask, validatingService } from "./validator";

// ajv resolves `$ref`s and `$id`s with fast-uri. fast-uri was forced from v3
// to v4 by a pnpm override in Oct 2026 (#1712), outside the ^3 range ajv
// declares. The bulk schema reaches the task schema through
// `$ref: "/properties/task"`, so the bulk cases below fail if reference
// resolution breaks. The errorMessage cases cover ajv-errors.

const task = (overrides: Partial<TaskDefinitionDto> = {}) =>
  ({
    name: "my_task-1",
    retryCount: 3,
    timeoutSeconds: 60,
    timeoutPolicy: TaskTimeoutPolicy.RETRY,
    retryLogic: TaskRetryLogic.FIXED,
    inputKeys: ["a"],
    outputKeys: ["b"],
    ...overrides,
  }) as TaskDefinitionDto;

const messages = (errors: ReturnType<typeof validateTask>) =>
  (errors ?? []).map((e) => `${e.instancePath} ${e.message}`);

describe("validateTask (single)", () => {
  it("accepts a valid task", () => {
    expect(validateTask(task(), false)).toBeNull();
  });

  it("requires a name", () => {
    const errors = validateTask(task({ name: undefined }), false);
    expect(errors?.[0]).toMatchObject({
      keyword: "required",
      params: { missingProperty: "name" },
    });
  });

  it("uses the custom message for an invalid name", () => {
    expect(messages(validateTask(task({ name: "bad name!" }), false))).toEqual([
      "/name Don't allow special characters. Normal characters, numbers and hyphens are allowed.",
    ]);
  });

  it("uses the custom message for an unknown enum value", () => {
    expect(
      messages(
        validateTask(
          task({ timeoutPolicy: "NOPE" as TaskTimeoutPolicy }),
          false,
        ),
      ),
    ).toEqual([
      "/timeoutPolicy must be one of allowed values: RETRY | TIME_OUT_WF | ALERT_ONLY.",
    ]);
    expect(
      messages(
        validateTask(task({ retryLogic: "NOPE" as TaskRetryLogic }), false),
      ),
    ).toEqual([
      "/retryLogic must be one of allowed values: FIXED | LINEAR_BACKOFF | EXPONENTIAL_BACKOFF.",
    ]);
  });

  it("reports every error, not just the first (allErrors)", () => {
    const errors = validateTask(
      task({
        name: "bad name!",
        retryCount: "3" as unknown as number,
        taskStatusListenerEnabled: "yes" as unknown as boolean,
      }),
      false,
    );
    expect(messages(errors)).toEqual(
      expect.arrayContaining([
        expect.stringMatching(/^\/name /),
        "/retryCount must be integer",
        "/taskStatusListenerEnabled must be boolean.",
      ]),
    );
  });
});

describe("validateTask (bulk, via $ref)", () => {
  it("accepts a list of valid tasks", () => {
    expect(
      validateTask([task(), task({ name: "other_task" })], true),
    ).toBeNull();
  });

  it("applies the referenced task schema to each item", () => {
    const errors = validateTask(
      [task(), task({ name: "bad name!" }), task({ name: undefined })],
      true,
    );
    expect(errors).not.toBeNull();
    expect(errors!.map((e) => e.instancePath)).toEqual(
      expect.arrayContaining(["/1/name", "/2"]),
    );
  });

  it("rejects duplicate tasks (uniqueItems)", () => {
    const errors = validateTask([task(), task()], true);
    expect(errors?.some((e) => e.keyword === "uniqueItems")).toBe(true);
  });
});

describe("validatingService", () => {
  it("returns no errors for a valid task", async () => {
    await expect(validatingService(task(), false)).resolves.toEqual({
      error: {},
      numberOfError: 0,
    });
  });

  it("returns errors keyed by field", async () => {
    const result = await validatingService(task({ name: "bad name!" }), false);
    expect(result.numberOfError).toBe(1);
    expect(result.error).toHaveProperty("name");
  });
});
