import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { SimulatorPage } from "./SimulatorPage";

export const meta: PageMeta = {
  path: "/simulator",
  label: "Simulator",
  order: 90,
  nav: true,
  demoOnly: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/simulator",
  component: SimulatorPage,
});
