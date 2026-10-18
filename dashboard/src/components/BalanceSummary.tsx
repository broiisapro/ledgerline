import { formatMinorUnits } from "../api/format";

const LABEL = "text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400";

/**
 * Pending / posted / available in normal-side presentation, rendered through the exponent table so
 * JPY never shows decimals and a negative value (below the account's normal balance) keeps its
 * sign everywhere.
 */
export function BalanceSummary({
  currency,
  pendingMinor,
  postedMinor,
  availableMinor,
}: {
  currency: string;
  pendingMinor: number;
  postedMinor: number;
  availableMinor: number;
}) {
  const values = [
    { label: "Pending", minor: pendingMinor },
    { label: "Posted", minor: postedMinor },
    { label: "Available", minor: availableMinor },
  ];
  return (
    <dl className="grid gap-3 sm:grid-cols-3">
      {values.map((value) => (
        <div key={value.label} className="rounded-lg border border-slate-200 bg-white p-3 dark:border-slate-800 dark:bg-slate-900">
          <dt className={LABEL}>{value.label}</dt>
          <dd className="mt-1 text-lg font-semibold tabular-nums">{formatMinorUnits(value.minor, currency)}</dd>
        </div>
      ))}
    </dl>
  );
}
