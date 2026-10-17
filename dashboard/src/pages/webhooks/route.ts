import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { WebhooksPage } from "./WebhooksPage";

export const meta: PageMeta = {
  path: "/webhooks",
  label: "Webhooks",
  order: 50,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/webhooks",
  component: WebhooksPage,
});
