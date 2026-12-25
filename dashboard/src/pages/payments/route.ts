import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/payments",
  label: "Payments",
  order: 10,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/payments",
  component: lazyPage(() => import("./PaymentsPage").then((page) => page.PaymentsPage)),
});
