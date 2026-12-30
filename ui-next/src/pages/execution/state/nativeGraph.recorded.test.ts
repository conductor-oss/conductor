import { describe, expect, it } from "vitest";
import { withNativeGraph } from "./nativeGraph";
import recorded from "./nativeGraph.recorded.json";

/**
 * Executions a server recorded, cut down to the fields the drawing reads. Each says what its Java
 * code did: the status and the iterations of each of its loops.
 */
describe("a recorded execution draws its loops as its code ran them", () => {
  it.each(recorded.map((r) => [r.name, r] as const))(
    "%s",
    (_, { execution, loops }) => {
      const { tasks } = withNativeGraph(execution as any) as any;
      const drawn = tasks
        .filter((t: any) => t.taskId.startsWith("native-loop:"))
        .map((t: any) => [
          t.referenceTaskName,
          { status: t.status, iteration: t.iteration },
        ]);
      expect(Object.fromEntries(drawn)).toEqual(loops);
    },
  );
});
