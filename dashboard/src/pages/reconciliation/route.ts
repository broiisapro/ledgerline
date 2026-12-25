import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/reconciliation",
  label: "Reconciliation",
  order: 70,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/reconciliation",
  component: lazyPage(() => import("./ReconciliationPage").then((page) => page.ReconciliationPage)),
});
