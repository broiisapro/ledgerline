import type { components } from "../api/schema";

type ReviewStatus = components["schemas"]["ReviewStatus"];

const REVIEW_STYLES: Record<ReviewStatus, string> = {
  pending: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  approved: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  rejected: "bg-red-100 text-red-900 dark:bg-red-950 dark:text-red-200",
};

/** Where a held payment's review stands. "pending" alone would read like a payment state. */
export function ReviewStatusBadge({ status }: { status: ReviewStatus }) {
  return (
    <span className={`inline-flex whitespace-nowrap rounded-full px-2 py-0.5 text-xs font-medium ${REVIEW_STYLES[status]}`}>
      {status === "pending" ? "in review" : status}
    </span>
  );
}
