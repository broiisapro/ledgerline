import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/payouts",
  label: "Payouts",
  order: 40,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/payouts",
  component: lazyPage(() => import("./PayoutsPage").then((page) => page.PayoutsPage)),
});
