import { setupServer } from "msw/node";

import { handlers } from "./handlers";

/** Node interceptor used by the Vitest suite. */
export const server = setupServer(...handlers);
