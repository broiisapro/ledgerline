import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/payments/$paymentIntentId",
  label: "Payment detail",
  order: 15,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/payments/$paymentIntentId",
  component: lazyPage(() => import("./PaymentDetailPage").then((page) => page.PaymentDetailPage)),
});
