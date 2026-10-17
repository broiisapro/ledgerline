import { useQuery, useQueryClient } from "@tanstack/react-query";

import { api } from "../api/client";
import type { components } from "../api/schema";

export type Session = components["schemas"]["Session"];
export type Merchant = components["schemas"]["Merchant"];
export type User = components["schemas"]["User"];

export const sessionQueryKey = ["session"] as const;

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
        return null;
      }
      if (data === undefined) {
        throw new Error(`GET /auth/me failed with ${response.status}`);
      }
      return data;
    },
  });
}

/** Clears the session cookie server-side, then refetches the session query. */
export function useSignOut(): () => Promise<void> {
  const queryClient = useQueryClient();
  return async () => {
    await api.POST("/auth/logout");
    await queryClient.invalidateQueries({ queryKey: sessionQueryKey });
  };
}
