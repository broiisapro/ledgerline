import { useQuery } from "@tanstack/react-query";
import { useMemo } from "react";

import { isDemoMode, useSession } from "../auth/session";
import { api } from "./client";
import { problemDetail } from "./errors";

/**
 * The query key of the API clock. A clock advance writes the new instant here
 * (`queryClient.setQueryData`) so every page's default date moves with it without another read.
 */
export const apiClockQueryKey = ["api-clock"] as const;

export interface ApiNow {
  /**
   * The instant default dates should use. `null` only while a demo session's clock is being read;
   * the controls then stay empty instead of briefly showing the browser's wall clock.
   */
  now: Date | null;
  /** True when `now` came from the API's simulated clock rather than the browser. */
  simulated: boolean;
}

/**
 * The dashboard's "now" for default dates (decision K49). In demo mode the API is the source of
 * truth: its clock is the one the seed and the simulator advance, so it can be weeks ahead of the
 * browser's wall clock. Outside demo mode the browser clock is right.
 *
 * The clock is read from the `as_of` of `GET /v1/balances`, which every demo session can call and
 * which is the ledger's own answer to "what time is it". It is cached for the session
 * (`staleTime: Infinity`) and refreshed explicitly after a clock advance. If the read fails, the
 * browser clock is the fallback rather than a page with no dates at all.
 */
export function useApiNow(): ApiNow {
  const session = useSession();
  const demoMode = isDemoMode(session.data);
  const browserNow = useMemo(() => new Date(), []);

  const clock = useQuery({
    queryKey: apiClockQueryKey,
    enabled: demoMode,
    staleTime: Infinity,
    gcTime: Infinity,
    retry: 1,
    queryFn: async (): Promise<string> => {
      const { data, error, response } = await api.GET("/v1/balances");
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/balances failed with ${response.status}`));
      }
      return data.as_of;
    },
  });

  if (!demoMode) {
    return { now: browserNow, simulated: false };
  }
  if (clock.data !== undefined) {
    return { now: new Date(clock.data), simulated: true };
  }
  if (clock.isError) {
    return { now: browserNow, simulated: false };
  }
  return { now: null, simulated: true };
}

function pad(value: number, width = 2): string {
  return String(value).padStart(width, "0");
}

/**
 * The value a native `datetime-local` input expects, in the browser's own zone. The input has no
 * time zone: it displays local time and the page converts the value back to an instant with
 * `new Date(value)`, which is why a UTC instant must be rendered through this function.
 */
export function toLocalDateTimeInput(date: Date, options: { seconds?: boolean } = {}): string {
  const base = `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(
    date.getMinutes(),
  )}`;
  return options.seconds === true ? `${base}:${pad(date.getSeconds())}` : base;
}

/** The UTC calendar date of an instant, the form the API's business dates use. */
export function utcDate(date: Date): string {
  return `${date.getUTCFullYear()}-${pad(date.getUTCMonth() + 1)}-${pad(date.getUTCDate())}`;
}

/**
 * The start of the last minute of an instant's UTC business day (23:59 UTC). The payments date
 * filters default their upper bound to this rather than to the exact instant, so a payment created
 * moments later in the same simulated day is still inside the default range, and the value
 * round-trips through a `datetime-local` input, which is minute-precision by default.
 */
export function endOfUtcDay(date: Date): Date {
  const startOfDay = Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), date.getUTCDate());
  return new Date(startOfDay + 24 * 60 * 60 * 1000 - 60 * 1000);
}
