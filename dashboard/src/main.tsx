import { RouterProvider } from "@tanstack/react-router";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";

import "./index.css";
import { Providers } from "./providers";
import { router } from "./router";

/**
 * The dashboard builds against the contract's examples through MSW in development; production and
 * the compose demo talk to the real API from the same origin.
 */
async function enableContractMocks(): Promise<void> {
  if (!import.meta.env.DEV) {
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
