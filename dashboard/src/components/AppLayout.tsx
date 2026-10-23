import { Link } from "@tanstack/react-router";
import type { ReactNode } from "react";

import { isDemoMode, useSession, useSignOut } from "../auth/session";
import { navItems } from "../router/pages";
import { LoginScreen } from "./LoginScreen";
import { SlowServerBanner } from "./SlowServerBanner";

export const FOOTER_TEXT = "Simulation only. No real card data. Not PCI scope.";

const NAV_LINK =
  "inline-flex items-center rounded-md px-3 py-1.5 text-sm font-medium text-slate-600 outline-none hover:bg-slate-200 hover:text-slate-900 focus-visible:ring-2 focus-visible:ring-sky-500 dark:text-slate-300 dark:hover:bg-slate-800 dark:hover:text-white";
const NAV_LINK_ACTIVE =
  "inline-flex items-center rounded-md px-3 py-1.5 text-sm font-medium bg-slate-900 text-white outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:bg-slate-100 dark:text-slate-900";

/**
 * The application shell: signed-out visitors get the login screen, signed-in merchants get the
 * navigation, the page content and the always-present simulation footer. Navigation is built from
 * the `meta` export of each `pages/<page>/route.ts`, so adding a page never edits this file.
 */
export function AppLayout({ children }: { children: ReactNode }) {
  const session = useSession();
  const signOut = useSignOut();
  const merchant = session.data?.merchant;
  // The simulator console is a demo-mode page; its entry hides everywhere else (decision K6/K17).
  const visibleNavItems = navItems.filter((item) => item.demoOnly !== true || isDemoMode(session.data));

  return (
    <div className="flex min-h-screen flex-col bg-slate-50 text-slate-900 dark:bg-slate-950 dark:text-slate-100">
      <SlowServerBanner />
      <a
        href="#main"
        className="sr-only focus:not-sr-only focus:absolute focus:left-4 focus:top-4 focus:z-50 focus:rounded-md focus:bg-white focus:px-3 focus:py-2 focus:text-sm focus:shadow dark:focus:bg-slate-900"
      >
        Skip to content
      </a>

      {session.isPending ? (
        <p role="status" className="flex flex-1 items-center justify-center p-16 text-sm text-slate-500 dark:text-slate-400">
          Loading session…
        </p>
      ) : session.isError ? (
        <p role="alert" className="flex flex-1 items-center justify-center p-16 text-sm text-red-600">
          {session.error instanceof Error ? session.error.message : "The session could not be loaded."}
        </p>
      ) : session.data === null ? (
        <main id="main" tabIndex={-1} className="flex w-full flex-1 flex-col outline-none">
          <LoginScreen />
        </main>
      ) : (
        <>
          <header className="border-b border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
            <div className="mx-auto flex w-full max-w-7xl flex-wrap items-center justify-between gap-3 px-4 py-3">
              <div className="flex items-baseline gap-3">
                <span className="text-base font-semibold tracking-tight">Ledgerline</span>
                <span className="text-xs text-slate-500 dark:text-slate-400">{merchant?.name}</span>
              </div>
              <button
                type="button"
                onClick={() => {
                  void signOut();
                }}
                className="rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:hover:bg-slate-800"
              >
                Sign out
              </button>
            </div>
            <nav aria-label="Sections" className="mx-auto w-full max-w-7xl px-4 pb-3">
              <ul className="flex flex-wrap gap-1">
                {visibleNavItems.map((item) => (
                  <li key={item.path}>
                    <Link to={item.path} className={NAV_LINK} activeProps={{ className: NAV_LINK_ACTIVE }}>
                      {item.label}
                    </Link>
                  </li>
                ))}
              </ul>
            </nav>
          </header>

          <main id="main" tabIndex={-1} className="mx-auto w-full max-w-7xl flex-1 px-4 py-6 outline-none">
            {children}
          </main>
        </>
      )}

      <footer className="border-t border-slate-200 bg-white px-4 py-3 text-center text-xs text-slate-600 dark:border-slate-800 dark:bg-slate-900 dark:text-slate-400">
        {FOOTER_TEXT}
      </footer>
    </div>
  );
}
