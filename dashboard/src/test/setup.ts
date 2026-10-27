import "@testing-library/jest-dom/vitest";

import { cleanup } from "@testing-library/react";
import { afterAll, afterEach, beforeAll, vi } from "vitest";

import { resetMockState } from "../mocks/handlers";
import { server } from "../mocks/node";

// jsdom does not implement scrolling; TanStack Router restores scroll position on navigation.
Object.defineProperty(window, "scrollTo", { value: () => undefined, writable: true });

beforeAll(() => {
  server.listen({ onUnhandledFrame: "error" });
});

afterEach(() => {
  cleanup();
  server.resetHandlers();
  resetMockState();
  // A test that switches to fake timers must restore them in its own `afterEach`. A leak freezes
  // every later async query in the same file — a 1 s `findBy*` then polls a clock that never
  // advances — which is one of the ways a suite turns flaky on a busy machine (K55).
  if (vi.isFakeTimers()) {
    throw new Error("a test leaked fake timers; call vi.useRealTimers() in its afterEach");
  }
});

afterAll(() => {
  server.close();
});
