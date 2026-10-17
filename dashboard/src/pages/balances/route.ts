import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { BalancesPage } from "./BalancesPage";

export const meta: PageMeta = {
  path: "/balances",
  label: "Balances",
  order: 20,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/balances",
  component: BalancesPage,
});
