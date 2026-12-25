import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/money-requests",
  label: "Money requests",
  order: 45,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/money-requests",
  component: lazyPage(() => import("./MoneyRequestsPage").then((page) => page.MoneyRequestsPage)),
});
