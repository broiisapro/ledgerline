import "@testing-library/jest-dom/vitest";

import { cleanup } from "@testing-library/react";
import { afterAll, afterEach, beforeAll } from "vitest";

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
});

afterAll(() => {
  server.close();
});
