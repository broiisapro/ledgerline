import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { ReportsPage } from "./ReportsPage";

export const meta: PageMeta = {
  path: "/reports",
  label: "Reports",
  order: 80,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/reports",
  component: ReportsPage,
});
