import { TaskStatus } from "types/TaskStatus";

/**
 * Returns the display status for a single DO_WHILE iteration in the fallback
 * rendering path (where the server has not returned per-iteration status data).
 *
 * - The iteration the loop stopped on (or is in) has the parent task's own status,
 *   also when it has output: the output names what ran in it, failed or not.
 * - If the iteration's numeric key exists in the parent task's outputData, the
 *   iteration completed → COMPLETED.
 * - Otherwise the loop is still active on this iteration or it
 *   failed/timed-out here → inherit the parent task's own status.
 */
export function deriveFallbackIterationStatus(
  iteration: number,
  outputData: Record<string, unknown>,
  taskStatus: TaskStatus,
  lastIteration?: number,
): TaskStatus {
  if (iteration === lastIteration) return taskStatus;
  return Object.prototype.hasOwnProperty.call(outputData, String(iteration))
    ? TaskStatus.COMPLETED
    : taskStatus;
}

/**
 * Returns true when the iteration's output data entry carries the _summarized
 * sentinel, or when the key is absent and the task is no longer processing
 * (implying older records were pruned by keepLastN).
 */
export function isIterationSummarized(
  option: number,
  outputData: Record<string, unknown>,
  isTaskProcessing: boolean,
): boolean {
  if (!Object.prototype.hasOwnProperty.call(outputData, option.toString())) {
    return !isTaskProcessing;
  }
  const val = outputData[option.toString()];
  return (
    val !== null &&
    typeof val === "object" &&
    (val as Record<string, unknown>)["_summarized"] === true
  );
}

export function getOrderedIterationKeys(
  outputData: Record<string, any>,
  selectedTask: { iteration?: number },
): number[] {
  const numericOutputKeys = Object.keys(outputData)
    .map(Number)
    .filter((k) => !isNaN(k));

  const maxFromOutputData =
    numericOutputKeys.length > 0 ? Math.max(...numericOutputKeys) : 0;
  const maxFromTask =
    typeof selectedTask.iteration === "number" ? selectedTask.iteration : 0;
  const totalIterations = Math.max(maxFromOutputData, maxFromTask);

  if (totalIterations > 0) {
    return Array.from(
      { length: totalIterations },
      (_, i) => totalIterations - i,
    );
  }

  numericOutputKeys.sort((a, b) => b - a);
  return numericOutputKeys;
}
