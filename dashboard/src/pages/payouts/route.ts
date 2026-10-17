import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { PayoutsPage } from "./PayoutsPage";

export const meta: PageMeta = {
  path: "/payouts",
  label: "Payouts",
  order: 40,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/payouts",
  component: PayoutsPage,
});
