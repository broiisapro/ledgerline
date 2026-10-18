import { useQuery, useQueryClient } from "@tanstack/react-query";

import { api, setCsrfToken } from "../api/client";
import type { components } from "../api/schema";

export type Session = components["schemas"]["Session"];
export type Merchant = components["schemas"]["Merchant"];
export type User = components["schemas"]["User"];

export const sessionQueryKey = ["session"] as const;

/**
 * The CSRF token the session declares (decisions K14, K26): `GET /auth/me` and the login response
 * carry it, and every mutating session request sends it back as `X-CSRF-Token`. The client stores
 * it from the session response so no request has to invent one.
 */
export function csrfTokenOf(session: Session): string {
  return session.csrf_token;
}

/**
 * Whether the dashboard is in demo mode. The session's declared flag gates the simulator console
 * and its navigation entry (FR-1.29), so the same build behaves correctly against a demo API and a
 * plain one.
 */
export function isDemoMode(session: Session | null | undefined): boolean {
  return session?.demo_mode === true;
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
