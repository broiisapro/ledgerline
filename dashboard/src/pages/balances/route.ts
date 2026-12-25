import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/balances",
  label: "Balances",
  order: 20,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/balances",
  component: lazyPage(() => import("./BalancesPage").then((page) => page.BalancesPage)),
});
