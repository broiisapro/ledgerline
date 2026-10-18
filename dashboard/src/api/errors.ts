import type { components } from "./schema";

export type ApiProblem = components["schemas"]["Problem"];

/**
 * The RFC 9457 `detail` of an error response body, or the supplied fallback when the body is not
 * a problem document. Every mutating and reading endpoint answers errors in that shape, so the
 * dashboard can always tell the user what actually went wrong.
 */
export function problemDetail(error: unknown, fallback: string): string {
  if (typeof error === "object" && error !== null && "detail" in error) {
    const { detail } = error as { detail?: unknown };
    if (typeof detail === "string" && detail.length > 0) {
      return detail;
    }
  }
  return fallback;
}
