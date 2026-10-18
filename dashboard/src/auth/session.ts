import { useQuery, useQueryClient } from "@tanstack/react-query";

import { api, setCsrfToken } from "../api/client";
import type { components } from "../api/schema";

export type Session = components["schemas"]["Session"];
export type Merchant = components["schemas"]["Merchant"];
export type User = components["schemas"]["User"];

export const sessionQueryKey = ["session"] as const;

/**
 * The CSRF token decision K14 promises from `GET /auth/me`. The contract's information block says
 * the session response carries it, but the `Session` schema does not declare the field yet
 * (agent-e's #19/#20 own that amendment), so it is read guardedly: the moment the API returns a
 * string `csrf_token`, session-authenticated mutations start sending `X-CSRF-Token`.
 */
function csrfTokenOf(session: Session): string | null {
  const token = (session as { csrf_token?: unknown }).csrf_token;
  return typeof token === "string" && token.length > 0 ? token : null;
}

/**
 * Whether the dashboard is in demo mode, which gates the simulator console and its navigation
 * entry. The contract has no flag on the `Session` schema yet, so a boolean `demo_mode` on the
 * session response wins when present, and the build-time `VITE_DEMO_MODE` (set for the compose and
 * hosted demo environments) is the interim gate.
 */
export function isDemoMode(session: Session | null | undefined): boolean {
  const flag = session === null || session === undefined ? undefined : (session as { demo_mode?: unknown }).demo_mode;
  if (typeof flag === "boolean") {
    return flag;
  }
  return import.meta.env.VITE_DEMO_MODE === "true";
}

/**
 * Reads the dashboard session from `GET /auth/me`. A 401 is the signed-out state, not an error:
 * the login screen renders instead of the shell, and the browser sends (or omits) the
 * `ll_session` cookie because the client sets `credentials: "include"`.
 */
export function useSession() {
  return useQuery({
    queryKey: sessionQueryKey,
    queryFn: async (): Promise<Session | null> => {
      const { data, response } = await api.GET("/auth/me");
      if (response.status === 401) {
        setCsrfToken(null);
        return null;
      }
      if (data === undefined) {
        throw new Error(`GET /auth/me failed with ${response.status}`);
      }
      setCsrfToken(csrfTokenOf(data));
      return data;
    },
  });
}

/** Clears the session cookie server-side, then refetches the session query. */
export function useSignOut(): () => Promise<void> {
  const queryClient = useQueryClient();
  return async () => {
    await api.POST("/auth/logout");
    setCsrfToken(null);
    await queryClient.invalidateQueries({ queryKey: sessionQueryKey });
  };
}
