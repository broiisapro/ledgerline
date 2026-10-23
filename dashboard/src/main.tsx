import { RouterProvider } from "@tanstack/react-router";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";

import "./index.css";
import { Providers } from "./providers";
import { router } from "./router";

/**
 * The dashboard talks to the real API through the Vite proxy in development and from the same
 * origin in production (decision K6). MSW is opt-in: `VITE_MOCKS=true pnpm dev` serves the
 * contract's examples instead, which is useful for design work without a stack. Unit and component
 * tests always use the MSW node server (`src/test/setup.ts`), never this worker.
 */
async function enableContractMocks(): Promise<void> {
  if (!import.meta.env.DEV || import.meta.env.VITE_MOCKS !== "true") {
    return;
  }
  const { worker } = await import("./mocks/browser");
  await worker.start({ onUnhandledFrame: "bypass" });
}

const container = document.getElementById("root");
if (container === null) {
  throw new Error("#root is missing from index.html");
}

void enableContractMocks().then(() => {
  createRoot(container).render(
    <StrictMode>
      <Providers>
        <RouterProvider router={router} />
      </Providers>
    </StrictMode>,
  );
});
