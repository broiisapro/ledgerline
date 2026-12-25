import { ErrorComponent, type ErrorComponentProps } from "@tanstack/react-router";

import { PageLoadError } from "../router/lazyPage";

/** Shown inside the shell while the code of a page is on its way. */
export function PageLoading() {
  return (
    <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
      Loading page…
    </p>
  );
}

/**
 * Shown in place of a page whose code did not arrive: the connection failed, or a newer version of
 * the dashboard replaced the file. A reload helps in both cases, because it also fetches the current
 * `index.html` with the current file names. Any other error keeps the router's own error screen.
 */
export function PageError({ error }: ErrorComponentProps) {
  if (!(error instanceof PageLoadError)) {
    return <ErrorComponent error={error} />;
  }
  return (
    <section
      aria-labelledby="page-error-title"
      className="rounded-lg border border-slate-200 bg-white p-6 dark:border-slate-800 dark:bg-slate-900"
    >
      <div role="alert">
        <h1 id="page-error-title" className="text-xl font-semibold tracking-tight">
          This page could not be loaded
        </h1>
        <p className="mt-2 max-w-2xl text-sm text-slate-600 dark:text-slate-400">
          The connection failed, or the dashboard was updated since you opened it. Reload to try again.
        </p>
      </div>
      <button
        type="button"
        onClick={() => {
          window.location.reload();
        }}
        className="mt-4 rounded-md bg-slate-900 px-3 py-2 text-sm font-medium text-white shadow-sm outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white"
      >
        Reload page
      </button>
    </section>
  );
}
