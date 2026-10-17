import type { AnyRoute } from "@tanstack/react-router";

/**
 * One page module per directory under `src/pages`. A page registers itself by exporting `meta`
 * (navigation and ordering) and `route` (its TanStack Router route); this glob collects them, so
 * there is no central route table to edit when a page is added.
 */
export interface PageMeta {
  /** Route path, used for links and as the navigation key. */
  path: string;
  /** Navigation label. */
  label: string;
  /** Navigation order, ascending. */
  order: number;
  /** Show in the primary navigation. */
  nav?: boolean;
  /** Only meaningful when the API runs in demo mode (the simulator console). */
  demoOnly?: boolean;
}

export interface PageModule {
  meta: PageMeta;
  route: AnyRoute;
}

const modules = import.meta.glob<PageModule>("../pages/*/route.ts", { eager: true });

export const pages: PageModule[] = Object.values(modules).sort((a, b) => a.meta.order - b.meta.order);

if (import.meta.env.DEV) {
  const duplicates = pages.map((page) => page.meta.path).filter((path, index, all) => all.indexOf(path) !== index);
  if (duplicates.length > 0) {
    throw new Error(`duplicate page paths registered: ${duplicates.join(", ")}`);
  }
}

/** Navigation entries for every page that opts in through `meta.nav`. */
export const navItems = pages.filter((page) => page.meta.nav === true).map((page) => page.meta);
