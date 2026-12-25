import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/api-keys",
  label: "API keys",
  order: 60,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/api-keys",
  component: lazyPage(() => import("./ApiKeysPage").then((page) => page.ApiKeysPage)),
});
