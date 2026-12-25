import { useInfiniteQuery, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useParams } from "@tanstack/react-router";
import { useEffect, useMemo, useRef } from "react";

import { api } from "../../api/client";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { IntentStateBadge } from "../../components/IntentStateBadge";
import { type AccountIndex } from "../../components/PostingsTable";
import { Timestamp } from "../../components/Timestamp";
import { ReviewPanel } from "./ReviewPanel";
import { RiskCheck } from "./RiskCheck";
import { reloadAffectedByPayment } from "./reload";
import { Timeline } from "./Timeline";

type Account = components["schemas"]["Account"];
type PaymentIntent = components["schemas"]["PaymentIntent"];

/** The processor normally answers within seconds, and somebody may be watching for it. */
const PROCESSING_INTERVAL_MS = 2_000;
/** A held payment waits for a person, maybe for days, so the page only looks now and then. */
const REVIEW_INTERVAL_MS = 15_000;

/** True while the processor's answer is outstanding: only then does the timeline grow by itself. */
function isCharging(payment: PaymentIntent | undefined): boolean {
  return payment?.state === "processing" && payment.review_status !== "pending";
}

function paymentInterval(payment: PaymentIntent | undefined): number | false {
  if (isCharging(payment)) {
    return PROCESSING_INTERVAL_MS;
  }
  return payment?.state === "processing" ? REVIEW_INTERVAL_MS : false;
}

const LABEL = "text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400";

/** The two failure codes that don't come from the processor. */
const RISK_FAILURES = new Map([
  ["risk_blocked", "The risk check blocked this payment. The card was not charged."],
  ["risk_rejected", "A reviewer rejected this payment. The card was not charged."],
]);

/**
 * FR-1.29's payment detail page: the intent header plus one chronological timeline from
 * `GET /v1/payment_intents/{id}/timeline`, with the risk check and its
 * review between them. Everything is read through the typed client; the page
 * never hand-writes an API shape. While the payment is in `processing` the page asks again by
 * itself.
 */
export function PaymentDetailPage() {
  const { paymentIntentId } = useParams({ from: "/payments/$paymentIntentId" });
  const queryClient = useQueryClient();

  const intent = useQuery({
    queryKey: ["payment-intent", paymentIntentId],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/payment_intents/{id}", {
        params: { path: { id: paymentIntentId } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/payment_intents/${paymentIntentId} failed with ${response.status}`));
      }
      return data;
    },
    refetchInterval: ({ state }) => paymentInterval(state.data),
  });

  const timeline = useInfiniteQuery({
    queryKey: ["payment-timeline", paymentIntentId],
    initialPageParam: undefined as string | undefined,
    queryFn: async ({ pageParam, signal }) => {
      const { data, error, response } = await api.GET("/v1/payment_intents/{id}/timeline", {
        params: { path: { id: paymentIntentId }, query: { limit: 100, cursor: pageParam } },
        signal,
      });
      if (data === undefined) {
        throw new Error(
          problemDetail(
            error,
            `GET /v1/payment_intents/${paymentIntentId}/timeline failed with ${response.status}`,
          ),
        );
      }
      return data;
    },
    getNextPageParam: (lastPage) => lastPage.next_cursor ?? undefined,
    refetchInterval: isCharging(intent.data) ? PROCESSING_INTERVAL_MS : false,
  });

  // The timeline is a request of its own, so the last one may have been answered just before the
  // payment changed. Reading it once more after each change makes sure that it has the end as well.
  const status = intent.data && `${intent.data.state} ${intent.data.review_status ?? ""}`;
  const lastSeen = useRef<{ id: string; status: string }>(undefined);
  useEffect(() => {
    if (status === undefined) {
      return;
    }
    const before = lastSeen.current;
    lastSeen.current = { id: paymentIntentId, status };
    if (before !== undefined && before.id === paymentIntentId && before.status !== status) {
      void reloadAffectedByPayment(queryClient, paymentIntentId);
    }
  }, [paymentIntentId, queryClient, status]);

  const items = useMemo(() => {
    const all = timeline.data?.pages.flatMap((page) => page.data) ?? [];
    return [...all].sort((a, b) => a.occurred_at.localeCompare(b.occurred_at));
  }, [timeline.data]);

  const needsAccounts = items.some((item) => item.type === "ledger_entry");
  const ledgerAccounts = useQuery({
    queryKey: ["ledger-accounts"],
    enabled: needsAccounts,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/ledger/accounts", {
        params: { query: { limit: 100 } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/ledger/accounts failed with ${response.status}`));
      }
      return data;
    },
  });
  const accounts: AccountIndex = useMemo(
    () => new Map<string, Account>((ledgerAccounts.data?.data ?? []).map((account) => [account.id, account])),
    [ledgerAccounts.data],
  );

  if (intent.isPending) {
    return (
      <section aria-labelledby="payment-detail-title">
        <h1 id="payment-detail-title" className="sr-only">
          Payment detail
        </h1>
        <p role="status" className="p-8 text-center text-sm text-slate-500 dark:text-slate-400">
          Loading payment…
        </p>
      </section>
    );
  }

  // A failed reload keeps the payment on screen, and with it the answer to a review.
  if (intent.data === undefined) {
    return (
      <section aria-labelledby="payment-detail-title" className="space-y-4">
        <h1 id="payment-detail-title" className="sr-only">
          Payment detail
        </h1>
        <Link to="/payments" className="text-sm text-sky-700 hover:underline dark:text-sky-400">
          ← All payments
        </Link>
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          {intent.error instanceof Error ? intent.error.message : "The payment could not be loaded."}
        </p>
      </section>
    );
  }

  const payment = intent.data;
  const riskFailure = payment.failure_code === undefined ? undefined : RISK_FAILURES.get(payment.failure_code);
  // Every page of the timeline may repeat the risk check; the first one is always loaded.
  const risk = timeline.data?.pages[0]?.risk;

  return (
    <section aria-labelledby="payment-detail-title" className="space-y-6">
      <Link to="/payments" className="text-sm text-sky-700 hover:underline dark:text-sky-400">
        ← All payments
      </Link>

      {intent.isError && (
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          This payment could not be reloaded and may be out of date. {intent.error.message}
        </p>
      )}

      <div className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <div className="flex flex-wrap items-center gap-3">
          <h1 id="payment-detail-title" className="break-all font-mono text-lg font-semibold tracking-tight">
            {payment.id}
          </h1>
          <IntentStateBadge state={payment.state} />
          {payment.failure_code !== undefined && (
            <span className="text-xs font-medium text-red-600 dark:text-red-400">failure: {payment.failure_code}</span>
          )}
          {riskFailure !== undefined && (
            <span className="text-sm text-slate-600 dark:text-slate-400">{riskFailure}</span>
          )}
        </div>
        <p className="mt-2 text-3xl font-semibold tabular-nums">
          {formatMinorUnits(payment.amount_minor, payment.currency)}
        </p>
        <dl className="mt-4 grid gap-x-6 gap-y-3 text-sm sm:grid-cols-2 lg:grid-cols-3">
          <div>
            <dt className={LABEL}>Payment method</dt>
            <dd className="mt-0.5">
              {payment.payment_method !== undefined ? (
                <>
                  {payment.payment_method.brand} ···· {payment.payment_method.last4}
                  <span className="ml-2 text-xs text-slate-500 dark:text-slate-400">
                    exp {payment.payment_method.exp_month}/{payment.payment_method.exp_year}
                  </span>
                </>
              ) : (
                <span className="text-slate-500 dark:text-slate-400">—</span>
              )}
            </dd>
          </div>
          <div>
            <dt className={LABEL}>Description</dt>
            <dd className="mt-0.5">{payment.description ?? <span className="text-slate-500 dark:text-slate-400">—</span>}</dd>
          </div>
          <div>
            <dt className={LABEL}>Processor reference</dt>
            <dd className="mt-0.5 break-all font-mono text-xs">
              {payment.processor_ref ?? <span className="text-slate-500 dark:text-slate-400">—</span>}
            </dd>
          </div>
          <div>
            <dt className={LABEL}>Created</dt>
            <dd className="mt-0.5">
              <Timestamp value={payment.created_at} />
            </dd>
          </div>
          <div>
            <dt className={LABEL}>Updated</dt>
            <dd className="mt-0.5">
              <Timestamp value={payment.updated_at} />
            </dd>
          </div>
          <div>
            <dt className={LABEL}>Refunded</dt>
            <dd className="mt-0.5 tabular-nums">
              {payment.refunds.count === 0
                ? "—"
                : `${formatMinorUnits(payment.refunds.total_minor, payment.currency)} (${payment.refunds.count})`}
            </dd>
          </div>
        </dl>
      </div>

      <ReviewPanel key={payment.id} payment={payment} />

      {risk !== undefined && <RiskCheck risk={risk} currency={payment.currency} />}

      <section aria-labelledby="timeline-title" className="space-y-3">
        <h2 id="timeline-title" className="text-lg font-semibold tracking-tight">
          Timeline
        </h2>
        {timeline.isError && (
          <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {timeline.data !== undefined && "The timeline could not be reloaded and may be out of date. "}
            {timeline.error instanceof Error ? timeline.error.message : "The timeline could not be loaded."}
          </p>
        )}
        {timeline.isPending ? (
          <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
            Loading timeline…
          </p>
        ) : timeline.data === undefined ? null : items.length === 0 ? (
          <p className="rounded-md border border-dashed border-slate-300 px-3 py-6 text-center text-sm text-slate-500 dark:text-slate-400 dark:border-slate-700 ">
            No timeline items yet.
          </p>
        ) : (
          <Timeline items={items} accounts={accounts} />
        )}
        {timeline.hasNextPage && (
          <button
            type="button"
            disabled={timeline.isFetchingNextPage}
            onClick={() => void timeline.fetchNextPage()}
            className="rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800"
          >
            {timeline.isFetchingNextPage ? "Loading…" : "Load more"}
          </button>
        )}
      </section>
    </section>
  );
}
