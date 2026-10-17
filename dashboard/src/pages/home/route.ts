import { createRoute, redirect } from "@tanstack/react-router";

import { rootRoute } from "../../router/root";
import type { PageMeta } from "../../router/pages";

export const meta: PageMeta = {
  path: "/",
  label: "Home",
  order: 0,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/",
  beforeLoad: () => {
    throw redirect({ to: "/payments" });
  },
});
