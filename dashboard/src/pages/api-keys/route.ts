import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { ApiKeysPage } from "./ApiKeysPage";

export const meta: PageMeta = {
  path: "/api-keys",
  label: "API keys",
  order: 60,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/api-keys",
  component: ApiKeysPage,
});
