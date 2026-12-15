/**
 * Cache-busting for the runtime config script.
 *
 * Kept as a pure function so the transformation can be tested without loading
 * Vite, and under `src/` so the library build's declaration step (rooted at
 * `src/`) stays valid. The prefix already present on the script tag is
 * preserved, which makes
 * this safe for both root and non-root builds.
 */
export function injectContextJsHash(html: string, buildHash: string): string {
  return html.replace(
    /(<script[^>]*\bsrc=["'])([^"']*\/context\.js)(?:\?[^"']*)?(["'][^>]*><\/script>)/i,
    (_match, open: string, src: string, close: string) =>
      `${open}${src}?v=${buildHash}${close}`,
  );
}
