import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { PaymentsPage } from "./PaymentsPage";

export const meta: PageMeta = {
  path: "/payments",
  label: "Payments",
  order: 10,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/payments",
  component: PaymentsPage,
});
