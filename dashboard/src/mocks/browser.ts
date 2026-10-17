import { setupWorker } from "msw/browser";

import { handlers } from "./handlers";

/** Browser worker for `pnpm dev`; `public/mockServiceWorker.js` is committed. */
export const worker = setupWorker(...handlers);
