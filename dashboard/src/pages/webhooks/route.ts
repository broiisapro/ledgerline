import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/webhooks",
  label: "Webhooks",
  order: 50,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/webhooks",
  component: lazyPage(() => import("./WebhooksPage").then((page) => page.WebhooksPage)),
});
