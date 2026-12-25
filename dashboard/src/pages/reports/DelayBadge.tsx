import { useQuery } from "@tanstack/react-query";

import { api } from "../../api/client";
import { problemDetail } from "../../api/errors";

/**
 * The delay up to which the data counts as current. Events are relayed about twice a second, so an
 * event on its way is normally a second or two old. Five seconds leaves room for a short burst
 * without a warning, and is still too short for a merchant to notice.
 */
export const UP_TO_DATE_LIMIT_MS = 5_000;

/** How often the open page reads the delay again. */
export const DELAY_REFRESH_MS = 10_000;

/** A delay in the largest unit that keeps it readable, such as `12 s`, `3 min`, `5 h` or `2 days`. */
export function formatDelay(lagMs: number): string {
  const seconds = Math.round(lagMs / 1000);
  if (seconds < 60) {
    return `${seconds} s`;
  }
  const minutes = Math.round(seconds / 60);
  if (minutes < 60) {
    return `${minutes} min`;
  }
  const hours = Math.round(minutes / 60);
  return hours < 48 ? `${hours} h` : `${Math.round(hours / 24)} days`;
}

/**
 * How far the read models are behind. It shows nothing when they are off or when their state is
 * unknown: the report itself is right either way. It is not a live region, because a delay that
 * changes every few seconds would keep interrupting a screen reader.
 */
export function DelayBadge() {
  const status = useQuery({
    queryKey: ["read-model-status"],
    refetchInterval: DELAY_REFRESH_MS,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/read_models/status");
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/read_models/status failed with ${response.status}`));
      }
      return data;
    },
  });

  // After a failed refresh the last delay is still in `data`, but nobody knows if it still holds.
  if (!status.isSuccess || !status.data.enabled || status.data.consumers.length === 0) {
    return null;
  }

  const lagMs = Math.max(...status.data.consumers.map((consumer) => consumer.lag_ms));
  const late = lagMs > UP_TO_DATE_LIMIT_MS;
  return (
    <span
      className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-xs font-medium ${
        late
          ? "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200"
          : "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200"
      }`}
    >
      <svg
        aria-hidden="true"
        viewBox="0 0 16 16"
        className="size-3.5"
        fill="none"
        stroke="currentColor"
        strokeWidth="2"
        strokeLinecap="round"
        strokeLinejoin="round"
      >
        {late ? (
          <>
            <circle cx="8" cy="8" r="6" />
            <path d="M8 4.5V8l2.5 1.5" />
          </>
        ) : (
          <path d="m3 8.5 3.5 3.5L13 4.5" />
        )}
      </svg>
      {late ? `Data is about ${formatDelay(lagMs)} behind` : "Up to date"}
    </span>
  );
}
