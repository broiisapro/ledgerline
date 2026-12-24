import createClient from "openapi-fetch";

import type { paths } from "./schema";

/**
 * The typed client. Every request and response shape comes from `schema.d.ts`, which is produced
 * from `openapi/ledgerline.yaml` by `pnpm openapi:types`; nothing in this app hand-writes an API
 * type.
 *
 * - No `baseUrl`: requests are same-origin. In development `vite.config.ts` proxies `/v1` and
 *   `/auth` to the compose API; in production the SPA is served from the API origin.
 * - `credentials: "include"` sends the `ll_session` cookie used by `/auth/*` and `/v1/api_keys`.
 * - Every mutating request carries an `Idempotency-Key` when the caller did not set one, and the
 *   `Ledgerline-Version` header pins the representation documented in the contract.
 */
/**
 * Requests are same-origin. The origin is read at module load because a relative URL cannot be
 * resolved by every fetch implementation (jsdom under Vitest is one); in the browser this is
 * simply the page origin, and in development `vite.config.ts` proxies `/v1` and `/auth` to the
 * compose API. In production the SPA is served from the API origin.
 */
const sameOrigin =
  typeof window !== "undefined" && window.location.origin !== "null" ? window.location.origin : undefined;

export const api = createClient<paths>({
  baseUrl: sameOrigin,
  credentials: "include",
  // openapi-fetch captures `globalThis.fetch` when the client is created; resolve it per request
  // instead so interceptors installed after module load (MSW in tests and dev) see the calls.
  fetch: (request: Request) => globalThis.fetch(request),
});

const MUTATING_METHODS = new Set(["POST", "PUT", "PATCH", "DELETE"]);

export const API_VERSION = "2027-02-01";

/**
 * A fresh idempotency key for a mutating request. The contract types require callers to send one,
 * and the middleware below still fills in a key for any request that slips through without it.
 *
 * The key is an RFC 8941 bare token (FR-1.18), which has to start with a letter or `*`: a bare UUID
 * does not, so roughly five in eight UUIDs would be rejected with `400 invalid_request`. The `ik_`
 * prefix makes every generated key valid and recognizable in the store.
 */
export function newIdempotencyKey(): string {
  return `ik_${crypto.randomUUID()}`;
}

/**
 * The CSRF token for session-authenticated mutating requests. `auth/session.ts` sets it from the
 * session response whenever `GET /auth/me` resolves and clears it on sign-out; until the contract
 * declares where the token travels, this is the one place the dashboard keeps it. Requests made
 * before a session exists (sign-in) and after sign-out carry no token: there is no session to protect.
 */
let csrfToken: string | null = null;

export function setCsrfToken(token: string | null): void {
  csrfToken = token;
}

api.use({
  onRequest({ request }) {
    if (!request.headers.has("Ledgerline-Version")) {
      request.headers.set("Ledgerline-Version", API_VERSION);
    }
    if (MUTATING_METHODS.has(request.method.toUpperCase())) {
      if (!request.headers.has("Idempotency-Key")) {
        request.headers.set("Idempotency-Key", newIdempotencyKey());
      }
      if (csrfToken !== null && !request.headers.has("X-CSRF-Token")) {
        request.headers.set("X-CSRF-Token", csrfToken);
      }
    }
    return request;
  },
});
