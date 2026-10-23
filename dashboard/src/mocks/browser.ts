import { setupWorker } from "msw/browser";

import { handlers } from "./handlers";

/**
 * Browser worker for `VITE_MOCKS=true pnpm dev`; `public/mockServiceWorker.js` is committed.
 * The default dev server talks to the API through the proxy in `vite.config.ts`.
 */
export const worker = setupWorker(...handlers);
