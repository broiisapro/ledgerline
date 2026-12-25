import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/money-requests/$moneyRequestId",
  label: "Money request detail",
  order: 46,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/money-requests/$moneyRequestId",
  component: lazyPage(() => import("./MoneyRequestDetailPage").then((page) => page.MoneyRequestDetailPage)),
});
