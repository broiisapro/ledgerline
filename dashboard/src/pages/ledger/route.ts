import { createRoute } from "@tanstack/react-router";

import type { PageMeta } from "../../router/pages";
import { lazyPage } from "../../router/lazyPage";
import { rootRoute } from "../../router/root";

export const meta: PageMeta = {
  path: "/ledger",
  label: "Ledger explorer",
  order: 30,
  nav: true,
};

/** `/ledger?entry=je_…` highlights one journal entry, linked from payouts and reconciliation. */
export interface LedgerSearch {
  entry?: string;
}

export const route = createRoute({
  getParentRoute: () => rootRoute,
  path: "/ledger",
  validateSearch: (search: Record<string, unknown>): LedgerSearch => ({
    entry: typeof search.entry === "string" && search.entry.length > 0 ? search.entry : undefined,
  }),
  component: lazyPage(() => import("./LedgerExplorerPage").then((page) => page.LedgerExplorerPage)),
});
