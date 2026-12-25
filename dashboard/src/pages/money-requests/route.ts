import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { MoneyRequestsPage } from "./MoneyRequestsPage";

export const meta: PageMeta = {
  path: "/money-requests",
  label: "Money requests",
  order: 45,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/money-requests",
  component: MoneyRequestsPage,
});
