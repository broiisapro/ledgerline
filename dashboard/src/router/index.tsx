import { createRouter } from "@tanstack/react-router";

import { PageError, PageLoading } from "../components/PageStates";
import { pages } from "./pages";
import { rootRoute } from "./root";

/** The route tree: the root layout plus every page collected from `src/pages/<page>/route.ts`. */
export const routeTree = rootRoute.addChildren(pages.map((page) => page.route));

/**
 * Without a wait the shell and "Loading page…" are on screen at once: the router otherwise renders
 * nothing for a second on the first load. Without a minimum the status goes as soon as the page is
 * there, and links load a page's code on hover and focus, so it is rarely seen at all.
 */
export const routerOptions = {
  routeTree,
  defaultPreload: "intent",
  defaultPendingComponent: PageLoading,
  defaultPendingMs: 0,
  defaultPendingMinMs: 0,
  defaultErrorComponent: PageError,
} as const;

export const router = createRouter(routerOptions);

declare module "@tanstack/react-router" {
  interface Register {
    router: typeof router;
  }
}
