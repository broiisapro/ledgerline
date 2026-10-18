import type { components } from "../api/schema";

type PaymentIntentState = components["schemas"]["PaymentIntentState"];

const STATE_STYLES: Record<PaymentIntentState, string> = {
  requires_payment_method: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  processing: "bg-sky-100 text-sky-900 dark:bg-sky-950 dark:text-sky-200",
  succeeded: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  failed: "bg-red-100 text-red-900 dark:bg-red-950 dark:text-red-200",
  canceled: "bg-slate-200 text-slate-700 dark:bg-slate-800 dark:text-slate-300",
  partially_refunded: "bg-violet-100 text-violet-900 dark:bg-violet-950 dark:text-violet-200",
  refunded: "bg-violet-100 text-violet-900 dark:bg-violet-950 dark:text-violet-200",
  disputed: "bg-orange-100 text-orange-900 dark:bg-orange-950 dark:text-orange-200",
  dispute_lost: "bg-rose-100 text-rose-900 dark:bg-rose-950 dark:text-rose-200",
};

/** The payment intent's state, coloured consistently wherever an intent is shown. */
export function IntentStateBadge({ state }: { state: PaymentIntentState }) {
  return (
    <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${STATE_STYLES[state]}`}>
      {state}
    </span>
  );
}
