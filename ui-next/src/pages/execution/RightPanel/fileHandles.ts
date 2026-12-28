export const FILE_HANDLE_PREFIX = "conductor://file/";

const handlesIn = (node: unknown): string[] => {
  if (typeof node === "string") {
    return node.startsWith(FILE_HANDLE_PREFIX) ? [node] : [];
  }
  if (Array.isArray(node)) return node.flatMap(handlesIn);
  if (node && typeof node === "object") {
    return Object.values(node).flatMap(handlesIn);
  }
  return [];
};

/** Every distinct `conductor://file/<id>` handle anywhere in a value, in order. */
export const findFileHandles = (value: unknown): string[] => [
  ...new Set(handlesIn(value)),
];

export const fileIdOf = (handle: string) =>
  handle.startsWith(FILE_HANDLE_PREFIX)
    ? handle.slice(FILE_HANDLE_PREFIX.length)
    : handle;

/** The name to save a file under: an agent harness file is `<writer>@<encoded path>`. */
export const saveNameOf = (fileName: string) => {
  const at = fileName.indexOf("@");
  if (at < 0) return fileName;
  const path = decodeURIComponent(fileName.slice(at + 1));
  return path.split("/").pop() || fileName;
};
