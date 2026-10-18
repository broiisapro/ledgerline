import { useQuery } from "@tanstack/react-query";
import { useId, useState, type ReactNode } from "react";

import { api } from "../../api/client";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits, presentByNormalSide } from "../../api/format";
import type { components } from "../../api/schema";
import { Timestamp } from "../../components/Timestamp";

type TimelineItem = components["schemas"]["TimelineItem"];
type Account = components["schemas"]["Account"];
type Layer = components["schemas"]["Layer"];

export type AccountIndex = ReadonlyMap<string, Account>;

const TYPE_LABELS: Record<TimelineItem["type"], string> = {
  state_transition: "State transition",
  processor_attempt: "Processor call",
  ledger_entry: "Ledger entry",
  webhook_delivery: "Webhook delivery",
  refund: "Refund",
  dispute: "Dispute",
};

const TYPE_STYLES: Record<TimelineItem["type"], string> = {
  state_transition: "bg-sky-100 text-sky-900 dark:bg-sky-950 dark:text-sky-200",
  processor_attempt: "bg-violet-100 text-violet-900 dark:bg-violet-950 dark:text-violet-200",
  ledger_entry: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  webhook_delivery: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  refund: "bg-indigo-100 text-indigo-900 dark:bg-indigo-950 dark:text-indigo-200",
  dispute: "bg-rose-100 text-rose-900 dark:bg-rose-950 dark:text-rose-200",
};

const LAYER_STYLES: Record<Layer, string> = {
  POSTED: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  PENDING: "bg-sky-100 text-sky-900 dark:bg-sky-950 dark:text-sky-200",
  ENCUMBERED: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
};

const EXPAND_BUTTON =
  "mt-2 rounded-md border border-slate-300 px-2 py-1 text-xs font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:hover:bg-slate-800";

/**
 * One chronological list of everything that happened to an intent. Items are rendered in the
 * order given (the page sorts by `occurred_at`); each type shows its own detail, and the items
 * that need a second request (entry postings, delivery attempts, refund) reveal it on demand.
 */
export function Timeline({ items, accounts }: { items: TimelineItem[]; accounts: AccountIndex }) {
  return (
    <ol aria-label="Payment timeline" className="space-y-3">
      {items.map((item, index) => (
        <TimelineEntry key={`${item.type}-${item.occurred_at}-${index}`} item={item} accounts={accounts} />
      ))}
    </ol>
  );
}

function TimelineEntry({ item, accounts }: { item: TimelineItem; accounts: AccountIndex }) {
  switch (item.type) {
    case "state_transition": {
      const transition = item.state_transition;
      return (
        <EntryShell
          type={item.type}
          occurredAt={item.occurred_at}
          summary={item.summary}
          detail={
            transition !== undefined ? (
              <p>
                {transition.from} → {transition.to} · actor {transition.actor}
                {transition.reason !== undefined ? ` · ${transition.reason}` : ""}
              </p>
            ) : undefined
          }
        />
      );
    }
    case "processor_attempt": {
      const attempt = item.processor_attempt;
      return (
        <EntryShell
          type={item.type}
          occurredAt={item.occurred_at}
          summary={item.summary}
          detail={
            attempt !== undefined ? (
              <p>
                Attempt {attempt.attempt} · {attempt.outcome}
                {attempt.latency_ms !== undefined ? ` · ${attempt.latency_ms} ms` : ""}
                {attempt.processor_ref !== undefined ? ` · ${attempt.processor_ref}` : ""}
              </p>
            ) : undefined
          }
        />
      );
    }
    case "ledger_entry":
      return (
        <EntryShell
          type={item.type}
          occurredAt={item.occurred_at}
          summary={item.summary}
          detail={item.entry_id !== undefined ? <code className="font-mono">{item.entry_id}</code> : undefined}
          expanderLabel="postings"
        >
          {item.entry_id !== undefined ? <Postings entryId={item.entry_id} accounts={accounts} /> : null}
        </EntryShell>
      );
    case "webhook_delivery":
      return (
        <EntryShell
          type={item.type}
          occurredAt={item.occurred_at}
          summary={item.summary}
          detail={
            item.webhook_delivery_id !== undefined ? (
              <code className="font-mono">{item.webhook_delivery_id}</code>
            ) : undefined
          }
          expanderLabel="delivery attempts"
        >
          {item.webhook_delivery_id !== undefined ? (
            <DeliveryAttempts deliveryId={item.webhook_delivery_id} />
          ) : null}
        </EntryShell>
      );
    case "refund":
      return (
        <EntryShell
          type={item.type}
          occurredAt={item.occurred_at}
          summary={item.summary}
          detail={item.refund_id !== undefined ? <code className="font-mono">{item.refund_id}</code> : undefined}
          expanderLabel="refund details"
        >
          {item.refund_id !== undefined ? <RefundDetails refundId={item.refund_id} /> : null}
        </EntryShell>
      );
    case "dispute":
      return <EntryShell type={item.type} occurredAt={item.occurred_at} summary={item.summary} />;
  }
}

function EntryShell({
  type,
  occurredAt,
  summary,
  detail,
  expanderLabel,
  children,
}: {
  type: TimelineItem["type"];
  occurredAt: string;
  summary: string;
  detail?: ReactNode;
  expanderLabel?: string;
  children?: ReactNode;
}) {
  const [open, setOpen] = useState(false);
  const panelId = useId();
  const expandable = children !== undefined && children !== null && expanderLabel !== undefined;

  return (
    <li className="relative pl-6">
      <span aria-hidden="true" className="absolute bottom-0 left-0 top-0 w-px bg-slate-200 dark:bg-slate-800" />
      <span
        aria-hidden="true"
        className="absolute left-0 top-4 h-2.5 w-2.5 -translate-x-1/2 rounded-full border-2 border-slate-50 bg-slate-400 dark:border-slate-950 dark:bg-slate-500"
      />
      <div className="rounded-lg border border-slate-200 bg-white p-3 dark:border-slate-800 dark:bg-slate-900">
        <div className="flex flex-wrap items-center gap-2">
          <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${TYPE_STYLES[type]}`}>
            {TYPE_LABELS[type]}
          </span>
          <p className="text-sm font-medium">{summary}</p>
          <Timestamp value={occurredAt} className="ml-auto text-xs text-slate-500 dark:text-slate-400" />
        </div>
        {detail !== undefined && (
          <div className="mt-1.5 break-all text-xs text-slate-600 dark:text-slate-400">{detail}</div>
        )}
        {expandable && (
          <>
            <button
              type="button"
              aria-expanded={open}
              aria-controls={panelId}
              onClick={() => setOpen((current) => !current)}
              className={EXPAND_BUTTON}
            >
              {open ? "Hide" : "Show"} {expanderLabel}
            </button>
            {open && (
              <div id={panelId} className="mt-2">
                {children}
              </div>
            )}
          </>
        )}
      </div>
    </li>
  );
}

/**
 * A journal entry's postings, fetched on first expansion. Amounts are storage-signed on the wire
 * (debit positive); they are presented by the account's normal side, which is what the API's
 * account resource carries.
 */
function Postings({ entryId, accounts }: { entryId: string; accounts: AccountIndex }) {
  const entry = useQuery({
    queryKey: ["journal-entry", entryId],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/ledger/entries/{id}", {
        params: { path: { id: entryId } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/ledger/entries/${entryId} failed with ${response.status}`));
      }
      return data;
    },
  });

  if (entry.isPending) {
    return (
      <p role="status" className="text-xs text-slate-500 dark:text-slate-400">
        Loading postings…
      </p>
    );
  }
  if (entry.isError) {
    return (
      <p role="alert" className="text-xs text-red-600 dark:text-red-400">
        {entry.error instanceof Error ? entry.error.message : "The entry could not be loaded."}
      </p>
    );
  }

  return (
    <table className="min-w-full text-xs">
      <caption className="sr-only">Postings of entry {entryId}</caption>
      <thead>
        <tr className="text-left text-slate-500 dark:text-slate-400">
          <th scope="col" className="py-1 pr-3 font-medium">
            Account
          </th>
          <th scope="col" className="py-1 pr-3 font-medium">
            Layer
          </th>
          <th scope="col" className="py-1 text-right font-medium">
            Amount (normal side)
          </th>
        </tr>
      </thead>
      <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
        {entry.data.postings.map((posting, index) => {
          const account = accounts.get(posting.account_id);
          const presented = presentByNormalSide(posting.amount_minor, account?.normal_side ?? "debit");
          return (
            <tr key={`${posting.account_id}-${index}`}>
              <td className="py-1 pr-3">
                {account !== undefined ? (
                  account.name
                ) : (
                  <code className="font-mono">{posting.account_id}</code>
                )}
              </td>
              <td className="py-1 pr-3">
                <span className={`inline-flex rounded px-1.5 py-0.5 font-medium ${LAYER_STYLES[posting.layer]}`}>
                  {posting.layer}
                </span>
              </td>
              <td
                className="py-1 text-right tabular-nums"
                title={`${posting.amount_minor} minor units, debit positive on the wire`}
              >
                {formatMinorUnits(presented, posting.currency)}
              </td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

const DELIVERY_SEARCH_ENDPOINTS = 20;
const DELIVERY_SEARCH_PAGES = 10;

/**
 * A delivery's attempts. The contract has no `GET /v1/webhook_deliveries/{id}`; deliveries are
 * listed per endpoint, so the id is resolved by searching the merchant's endpoint delivery logs,
 * bounded so the lookup always terminates.
 */
function DeliveryAttempts({ deliveryId }: { deliveryId: string }) {
  const delivery = useQuery({
    queryKey: ["webhook-delivery", deliveryId],
    queryFn: async ({ signal }) => {
      const endpoints = await api.GET("/v1/webhook_endpoints", {
        params: { query: { limit: DELIVERY_SEARCH_ENDPOINTS } },
        signal,
      });
      if (endpoints.data === undefined) {
        throw new Error(
          problemDetail(endpoints.error, `GET /v1/webhook_endpoints failed with ${endpoints.response.status}`),
        );
      }
      for (const endpoint of endpoints.data.data) {
        let cursor: string | undefined;
        for (let page = 0; page < DELIVERY_SEARCH_PAGES; page += 1) {
          const listed = await api.GET("/v1/webhook_endpoints/{id}/deliveries", {
            params: { path: { id: endpoint.id }, query: { limit: 100, cursor } },
            signal,
          });
          if (listed.data === undefined) {
            throw new Error(
              problemDetail(
                listed.error,
                `GET /v1/webhook_endpoints/${endpoint.id}/deliveries failed with ${listed.response.status}`,
              ),
            );
          }
          const match = listed.data.data.find((candidate) => candidate.id === deliveryId);
          if (match !== undefined) {
            return match;
          }
          cursor = listed.data.next_cursor ?? undefined;
          if (cursor === undefined) {
            break;
          }
        }
      }
      return null;
    },
  });

  if (delivery.isPending) {
    return (
      <p role="status" className="text-xs text-slate-500 dark:text-slate-400">
        Loading delivery attempts…
      </p>
    );
  }
  if (delivery.isError) {
    return (
      <p role="alert" className="text-xs text-red-600 dark:text-red-400">
        {delivery.error instanceof Error ? delivery.error.message : "The delivery could not be loaded."}
      </p>
    );
  }
  if (delivery.data === null) {
    return (
      <p className="text-xs text-slate-500 dark:text-slate-400">
        No delivery record for <code className="font-mono">{deliveryId}</code> was found in the endpoint logs.
      </p>
    );
  }

  const attempts = delivery.data.attempts ?? [];
  return (
    <div className="space-y-1 text-xs text-slate-600 dark:text-slate-300">
      <p>
        Status {delivery.data.status} · {delivery.data.attempt_count} attempt(s)
      </p>
      {attempts.length === 0 ? (
        <p>No attempts recorded yet.</p>
      ) : (
        <ul className="space-y-1">
          {attempts.map((attempt) => (
            <li key={attempt.attempt} className="flex flex-wrap gap-2">
              <span className="font-medium">Attempt {attempt.attempt}</span>
              <Timestamp value={attempt.attempted_at} className="text-slate-500 dark:text-slate-400" />
              <span>{attempt.status_code !== undefined ? `HTTP ${attempt.status_code}` : (attempt.error ?? "no response")}</span>
              {attempt.latency_ms !== undefined && <span>{attempt.latency_ms} ms</span>}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

/** The refund behind a timeline item, fetched on first expansion. */
function RefundDetails({ refundId }: { refundId: string }) {
  const refund = useQuery({
    queryKey: ["refund", refundId],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/refunds/{id}", { params: { path: { id: refundId } } });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/refunds/${refundId} failed with ${response.status}`));
      }
      return data;
    },
  });

  if (refund.isPending) {
    return (
      <p role="status" className="text-xs text-slate-500 dark:text-slate-400">
        Loading refund…
      </p>
    );
  }
  if (refund.isError) {
    return (
      <p role="alert" className="text-xs text-red-600 dark:text-red-400">
        {refund.error instanceof Error ? refund.error.message : "The refund could not be loaded."}
      </p>
    );
  }

  return (
    <dl className="grid gap-x-6 gap-y-1 text-xs text-slate-600 dark:text-slate-300 sm:grid-cols-3">
      <div>
        <dt className="text-slate-500 dark:text-slate-400">Amount</dt>
        <dd className="tabular-nums">{formatMinorUnits(refund.data.amount_minor, refund.data.currency)}</dd>
      </div>
      <div>
        <dt className="text-slate-500 dark:text-slate-400">Status</dt>
        <dd>{refund.data.status}</dd>
      </div>
      <div>
        <dt className="text-slate-500 dark:text-slate-400">Reason</dt>
        <dd>{refund.data.reason ?? "—"}</dd>
      </div>
      <div>
        <dt className="text-slate-500 dark:text-slate-400">Created</dt>
        <dd>
          <Timestamp value={refund.data.created_at} />
        </dd>
      </div>
      {refund.data.entry_id !== undefined && (
        <div>
          <dt className="text-slate-500 dark:text-slate-400">Ledger entry</dt>
          <dd className="font-mono">{refund.data.entry_id}</dd>
        </div>
      )}
    </dl>
  );
}
