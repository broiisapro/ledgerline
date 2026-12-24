import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { MoneyRequestDetailPage } from "./MoneyRequestDetailPage";

export const meta: PageMeta = {
  path: "/money-requests/$moneyRequestId",
  label: "Money request detail",
  order: 46,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/money-requests/$moneyRequestId",
  component: MoneyRequestDetailPage,
});
