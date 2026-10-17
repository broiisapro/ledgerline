import { createRouter } from "@tanstack/react-router";

import { pages } from "./pages";
import { rootRoute } from "./root";

/** The route tree: the root layout plus every page collected from `src/pages/<page>/route.ts`. */
export const routeTree = rootRoute.addChildren(pages.map((page) => page.route));

export const router = createRouter({ routeTree, defaultPreload: "intent" });

declare module "@tanstack/react-router" {
  interface Register {
    router: typeof router;
  }
}
