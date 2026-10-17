import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { rootRoute } from "../../router/root";
import { LedgerExplorerPage } from "./LedgerExplorerPage";

export const meta: PageMeta = {
  path: "/ledger",
  label: "Ledger explorer",
  order: 30,
  nav: true,
};

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/ledger",
  component: LedgerExplorerPage,
});
