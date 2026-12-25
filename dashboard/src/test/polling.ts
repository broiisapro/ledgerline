import { act } from "@testing-library/react";
import { vi } from "vitest";

import { renderApp, signIn } from "./app";
import { FIND_TIMEOUT } from "./user";

/**
 * Renders a page that asks again by itself and lets the test decide when. Only intervals are faked,
 * because that is what TanStack Query polls with; the requests themselves and Testing Library's
 * timeouts stay real. The test file has to call `vi.useRealTimers()` in its `afterEach`.
 */
export async function renderPollingPage(path: string) {
  vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
  const sent = vi.spyOn(globalThis, "fetch");
  const { queryClient } = renderApp(path);
  await signIn();

  /** Waits for every answer, because a page that is still waiting for one doesn't ask again. */
  const answered = () => vi.waitUntil(() => queryClient.isFetching() === 0, FIND_TIMEOUT);

  return {
    /** Lets the page's intervals run for this long, and waits for the answers to what it asked. */
    async passTime(milliseconds: number): Promise<void> {
      await act(async () => {
        await answered();
        await vi.advanceTimersByTimeAsync(milliseconds);
        await answered();
      });
    },
    /** How many requests the page has sent to a path so far. */
    requests: (pathname: string): number =>
      sent.mock.calls.filter(([input]) => input instanceof Request && new URL(input.url).pathname === pathname).length,
  };
}

export type PollingPage = Awaited<ReturnType<typeof renderPollingPage>>;
