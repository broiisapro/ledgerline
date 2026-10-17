import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { PaymentDetailPage } from "./PaymentDetailPage";

export const meta: PageMeta = {
  path: "/payments/$paymentIntentId",
  label: "Payment detail",
  order: 15,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/payments/$paymentIntentId",
  component: PaymentDetailPage,
});
