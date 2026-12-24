import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { RiskBacktestPage } from "./RiskBacktestPage";

export const meta: PageMeta = {
  path: "/risk-backtest",
  label: "Risk backtest",
  order: 75,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/risk-backtest",
  component: RiskBacktestPage,
});
