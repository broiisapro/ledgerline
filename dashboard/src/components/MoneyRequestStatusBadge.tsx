import type { components } from "../api/schema";

type MoneyRequestStatus = components["schemas"]["MoneyRequestStatus"];

const STATUS_STYLES: Record<MoneyRequestStatus, string> = {
  requested: "bg-sky-100 text-sky-900 dark:bg-sky-950 dark:text-sky-200",
  accepted: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  declined: "bg-red-100 text-red-900 dark:bg-red-950 dark:text-red-200",
  expired: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  cancelled: "bg-slate-200 text-slate-700 dark:bg-slate-800 dark:text-slate-300",
};

/** A money request's status, coloured the same wherever a request is shown. */
export function MoneyRequestStatusBadge({ status }: { status: MoneyRequestStatus }) {
  return (
    <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${STATUS_STYLES[status]}`}>
      {status}
    </span>
  );
}
