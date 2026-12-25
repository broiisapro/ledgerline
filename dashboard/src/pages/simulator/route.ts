import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/simulator",
  label: "Simulator",
  order: 90,
  nav: true,
  demoOnly: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/simulator",
  component: lazyPage(() => import("./SimulatorPage").then((page) => page.SimulatorPage)),
});
