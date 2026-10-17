import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { ReconciliationPage } from "./ReconciliationPage";

export const meta: PageMeta = {
  path: "/reconciliation",
  label: "Reconciliation",
  order: 70,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/reconciliation",
  component: ReconciliationPage,
});
