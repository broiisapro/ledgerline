import { useEffect, useState } from "react";

/** How long the free tier may take before the dashboard admits the server is waking up. */
export const SLOW_SERVER_THRESHOLD_MS = 3000;

/** The API's own readiness endpoint; same origin in every deployment (decision K6). */
export const HEALTH_URL = "/actuator/health";

/**
 * The hosted demo runs on a free web service that spins down after 15 minutes of inactivity
 * (PRD section 14). Its first request can take about a minute, so the dashboard probes
 * `/actuator/health` and, once the probe has been pending for three seconds, shows a friendly
 * "waking up" status instead of leaving the operator staring at an empty page. The banner
 * disappears as soon as the probe settles, whether the server answered or the request failed.
 *
 * <p>The probe is deliberately fire-and-forget: it never gates rendering, never retries and never
 * surfaces an error of its own. A local compose stack answers in milliseconds, so it is invisible
 * there.
 */
export function SlowServerBanner({ healthUrl = HEALTH_URL }: { healthUrl?: string }) {
  const [slow, setSlow] = useState(false);

  useEffect(() => {
    let active = true;
    const controller = new AbortController();
    const timer = window.setTimeout(() => {
      if (active) {
        setSlow(true);
      }
    }, SLOW_SERVER_THRESHOLD_MS);

    const settle = () => {
      window.clearTimeout(timer);
      if (active) {
        setSlow(false);
      }
    };

    fetch(healthUrl, {
      signal: controller.signal,
      credentials: "include",
      headers: { Accept: "application/json" },
    }).then(settle, settle);

    return () => {
      active = false;
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [healthUrl]);

  if (!slow) {
    return null;
  }

  return (
    <div
      role="status"
      aria-live="polite"
      className="border-b border-amber-200 bg-amber-50 px-4 py-2 text-center text-sm text-amber-900 dark:border-amber-900 dark:bg-amber-950 dark:text-amber-100"
    >
      Waking up the server (free tier)…
    </div>
  );
}
