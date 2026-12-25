import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/reports",
  label: "Reports",
  order: 80,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/reports",
  component: lazyPage(() => import("./ReportsPage").then((page) => page.ReportsPage)),
});
