import { WorkflowExecution } from "types/Execution";
import { continuationsOf } from "./held";

/**
 * A value a native workflow's code recorded: what `once(name, ...)`, `now()` and `random()`
 * returned the first time the code reached them. Every later run of the code gets it back, so it
 * is not a task and has no step in the diagram; the continuation that recorded it keeps it.
 */
export interface RecordedValue {
  /** The name the code gave it, numbered when the code records it again (now, now_2). */
  name: string;
  value: unknown;
  /** The Java type it was recorded as, such as java.lang.String; absent when not given. */
  type?: string;
  /** The lane and number of the continuation that recorded it, such as main #1. */
  continuation: string;
  /** The task that continuation ran after; none for a lane's first. */
  afterTask?: string;
  /** Its task id, to open that task. */
  afterTaskId?: string;
}

const isTyped = (v: unknown): v is { value: unknown; type?: unknown } =>
  typeof v === "object" && v !== null && !Array.isArray(v) && "value" in v;

/** Every value the code recorded, in the order its continuations ran. */
export const recordedValuesOf = (
  execution?: Partial<WorkflowExecution>,
): RecordedValue[] =>
  continuationsOf(execution).flatMap((c) =>
    Object.entries(c.marker.recorded ?? {}).map(([name, raw]) => ({
      name,
      value: isTyped(raw) ? raw.value : raw,
      type: isTyped(raw) && typeof raw.type === "string" ? raw.type : undefined,
      continuation: `${c.lane} #${c.n}`,
      afterTask: c.task?.referenceTaskName,
      afterTaskId: c.task?.taskId,
    })),
  );

/** A Java type without its package or outer class: java.time.Instant is Instant. */
export const shortType = (type?: string) =>
  type
    ? type.substring(Math.max(type.lastIndexOf("."), type.lastIndexOf("$")) + 1)
    : "";

/** A value as text: a string as it is, anything else as JSON. */
export const valueText = (value: unknown) =>
  typeof value === "string" ? value : JSON.stringify(value);
