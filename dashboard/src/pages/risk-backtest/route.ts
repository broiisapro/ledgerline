import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/risk-backtest",
  label: "Risk backtest",
  order: 75,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/risk-backtest",
  component: lazyPage(() => import("./RiskBacktestPage").then((page) => page.RiskBacktestPage)),
});
