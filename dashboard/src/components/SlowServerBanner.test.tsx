import { act, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { SLOW_SERVER_THRESHOLD_MS, SlowServerBanner } from "./SlowServerBanner";

function deferredFetch() {
  let resolve!: (response: Response) => void;
  let reject!: (reason: unknown) => void;
  const promise = new Promise<Response>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  const fetchMock = vi.fn(() => promise);
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, resolve, reject };
}

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("SlowServerBanner", () => {
  it("stays hidden while the health probe is pending for less than three seconds", () => {
    vi.useFakeTimers();
    const probe = deferredFetch();

    render(<SlowServerBanner />);
    act(() => {
      vi.advanceTimersByTime(SLOW_SERVER_THRESHOLD_MS - 1);
    });

    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    expect(probe.fetchMock).toHaveBeenCalledWith(
      "/actuator/health",
      expect.objectContaining({ credentials: "include" }),
    );
  });

  it("shows the free-tier wake-up notice after three slow seconds and hides it once health answers", async () => {
    vi.useFakeTimers();
    const probe = deferredFetch();

    render(<SlowServerBanner />);
    act(() => {
      vi.advanceTimersByTime(SLOW_SERVER_THRESHOLD_MS);
    });

    expect(screen.getByRole("status")).toHaveTextContent("Waking up the server (free tier)…");

    await act(async () => {
      probe.resolve(new Response("{}", { status: 200, headers: { "Content-Type": "application/json" } }));
    });

    expect(screen.queryByRole("status")).not.toBeInTheDocument();
  });

  it("never shows the notice when the probe fails quickly", async () => {
    vi.useFakeTimers();
    const probe = deferredFetch();

    render(<SlowServerBanner />);
    await act(async () => {
      probe.reject(new TypeError("network down"));
    });
    act(() => {
      vi.advanceTimersByTime(SLOW_SERVER_THRESHOLD_MS);
    });

    expect(screen.queryByRole("status")).not.toBeInTheDocument();
  });
});
