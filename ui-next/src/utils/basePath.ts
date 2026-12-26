/**
 * Path helpers for hosting the UI under a configurable base path.
 *
 * Vite injects `import.meta.env.BASE_URL` at build time from `VITE_PUBLIC_URL`.
 * Router basename, in-app links and public asset URLs are all derived from that
 * single normalized value so they cannot drift apart. The API base is kept
 * separate: API requests stay at the origin root unless `VITE_API_BASE_URL` is
 * explicitly configured, because the reverse proxy may expose the API at the
 * root while the UI lives under a prefix.
 */

const ROOT = "/";
const SCHEME_URL = /^[a-z][a-z\d+.-]*:\/\//i;
const PROTOCOL_RELATIVE_EXTERNAL = /^\/\/[^/]*\.[^/]*(?:\/|$)/;
const NON_PATH_SCHEME = /^(?:data|mailto|tel|javascript|blob|about):/i;

/**
 * Normalize a configured base path to a leading slash with no trailing slash.
 * `"/"` is returned for empty values or unsafe input. Query strings, fragments,
 * absolute URLs, backslashes, percent-encoded dots and traversal segments are
 * rejected rather than silently changing where a request would land.
 */
export function normalizeBasePath(base?: string | null): string {
  if (typeof base !== "string" || !base.trim()) return ROOT;

  const value = base.trim().split(/[?#]/, 1)[0];
  if (
    !value ||
    SCHEME_URL.test(value) ||
    PROTOCOL_RELATIVE_EXTERNAL.test(value) ||
    value.includes("\\") ||
    /%2e/i.test(value)
  ) {
    return ROOT;
  }

  const withLeadingSlash = value.startsWith(ROOT) ? value : `${ROOT}${value}`;
  const segments = withLeadingSlash.split(ROOT);
  if (segments.some((segment) => segment === "." || segment === "..")) {
    return ROOT;
  }

  const clean = segments.filter(Boolean).join(ROOT);
  return clean ? `${ROOT}${clean}` : ROOT;
}

/**
 * Resolve an app-relative path (or public asset path) against a base path.
 * External URLs and fragment-only links are returned untouched. Query strings
 * and fragments are preserved, duplicate slashes are collapsed, and a path
 * that already starts with the base path is not prefixed a second time.
 */
export function withBasePath(path: string, base?: string | null): string {
  const normalizedBase = normalizeBasePath(base);
  if (typeof path !== "string" || !path) return normalizedBase;
  if (
    SCHEME_URL.test(path) ||
    PROTOCOL_RELATIVE_EXTERNAL.test(path) ||
    NON_PATH_SCHEME.test(path) ||
    path.startsWith("#")
  ) {
    return path;
  }

  const separator = path.search(/[?#]/);
  const rawPathname = separator === -1 ? path : path.slice(0, separator);
  const suffix = separator === -1 ? "" : path.slice(separator);

  const absolute = rawPathname.startsWith(ROOT)
    ? rawPathname
    : `${ROOT}${rawPathname}`;
  const segments = absolute.split(ROOT).filter(Boolean);
  if (segments.some((segment) => segment === "." || segment === "..")) {
    const fallbackBase = normalizedBase === ROOT ? ROOT : `${normalizedBase}/`;
    return `${fallbackBase}${suffix}`;
  }

  const normalizedPath = segments.length
    ? `${ROOT}${segments.join(ROOT)}`
    : ROOT;
  const trailingSlash =
    normalizedPath !== ROOT && rawPathname.endsWith(ROOT) ? ROOT : "";

  if (normalizedBase === ROOT) {
    return `${normalizedPath}${trailingSlash}${suffix}`;
  }
  if (
    normalizedPath === normalizedBase ||
    normalizedPath.startsWith(`${normalizedBase}${ROOT}`)
  ) {
    return `${normalizedPath}${trailingSlash}${suffix}`;
  }
  return `${normalizedBase}${normalizedPath}${trailingSlash}${suffix}`;
}

/** The normalized UI base path ("/" for a root deployment). */
export const UI_BASE_PATH = normalizeBasePath(import.meta.env.BASE_URL);

/** React Router expects no trailing slash and no basename at the root. */
export const ROUTER_BASENAME = UI_BASE_PATH === ROOT ? undefined : UI_BASE_PATH;

/** Internal navigation and generated in-app links. */
export const appPath = (path: string): string =>
  withBasePath(path, UI_BASE_PATH);

/** Public assets shipped in `ui-next/public`. */
export const assetPath = (path: string): string =>
  withBasePath(path, UI_BASE_PATH);

/** Empty means API requests stay at the origin root. */
export const API_BASE_PATH = normalizeBasePath(
  import.meta.env.VITE_API_BASE_URL,
);

/** API URLs. Independent of the UI base path. */
export function buildApiUrl(
  path: string,
  apiBase: string = API_BASE_PATH,
): string {
  return withBasePath(path, apiBase === ROOT ? "" : apiBase);
}

export const apiPath = (path: string): string => buildApiUrl(path);
