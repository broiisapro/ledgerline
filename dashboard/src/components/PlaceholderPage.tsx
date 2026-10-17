/**
 * Shared frame for pages that are scaffolded in Wave 0 and implemented in later epics. Each
 * placeholder names the contract operations the page will call, so the wiring work has an obvious
 * starting point.
 */
export function PlaceholderPage({
  title,
  description,
  endpoints,
}: {
  title: string;
  description: string;
  endpoints: string[];
}) {
  return (
    <section aria-labelledby="page-title" className="rounded-lg border border-slate-200 bg-white p-6 dark:border-slate-800 dark:bg-slate-900">
      <h1 id="page-title" className="text-xl font-semibold tracking-tight">
        {title}
      </h1>
      <p className="mt-2 max-w-2xl text-sm text-slate-600 dark:text-slate-400">{description}</p>
      <p className="mt-4 text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">
        Scaffolded in Epic 00; implemented in a later epic
      </p>
      <ul className="mt-3 flex flex-wrap gap-2">
        {endpoints.map((endpoint) => (
          <li
            key={endpoint}
            className="rounded-md bg-slate-100 px-2 py-1 font-mono text-xs text-slate-700 dark:bg-slate-800 dark:text-slate-300"
          >
            {endpoint}
          </li>
        ))}
      </ul>
    </section>
  );
}
