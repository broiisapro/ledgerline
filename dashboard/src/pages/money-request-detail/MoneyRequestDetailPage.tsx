import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useParams } from "@tanstack/react-router";
import { useEffect, useRef, useState, type ReactNode } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import { Dialog } from "../../components/Dialog";
import { MoneyRequestStatusBadge } from "../../components/MoneyRequestStatusBadge";
import { Timestamp } from "../../components/Timestamp";

const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";
const ALERT = "rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300";

/** Often enough to see the payer answer, and light enough for a request that stays open for days. */
const PAYER_INTERVAL_MS = 5_000;

/**
 * One money request with every field, its ledger entries, cancel and the bank message. While it
 * waits for the payer the page asks again by itself; every other status is final.
 */
export function MoneyRequestDetailPage() {
  const { moneyRequestId } = useParams({ from: "/money-requests/$moneyRequestId" });
  // The key drops an open dialog and old messages when the address changes to another request.
  return <MoneyRequestDetail key={moneyRequestId} id={moneyRequestId} />;
}

function MoneyRequestDetail({ id }: { id: string }) {
  const queryClient = useQueryClient();
  const [confirmOpen, setConfirmOpen] = useState(false);

  const query = useQuery({
    queryKey: ["money-request", id],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/money_requests/{id}", { params: { path: { id } } });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/money_requests/${id} failed with ${response.status}`));
      }
      return data;
    },
    refetchInterval: ({ state }) => (state.data?.status === "requested" ? PAYER_INTERVAL_MS : false),
  });

  const cancel = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.POST("/v1/money_requests/{id}/cancel", {
        params: { path: { id }, header: { "Idempotency-Key": newIdempotencyKey() } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /v1/money_requests/${id}/cancel failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (cancelled) => queryClient.setQueryData(["money-request", id], cancelled),
    // Reload after a failure too: a 409 means the payer or the expiry was faster, and after a lost
    // answer the request may be cancelled already.
    onSettled: () => {
      setConfirmOpen(false);
      void queryClient.invalidateQueries({ queryKey: ["money-request", id] });
      void queryClient.invalidateQueries({ queryKey: ["money-requests"] });
    },
  });

  const download = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.GET("/v1/money_requests/{id}/pacs008", {
        params: { path: { id } },
        parseAs: "blob",
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/money_requests/${id}/pacs008 failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (document) => saveFile(document, `pacs008-${id}.xml`),
  });

  const request = query.data;

  const status = request?.status;
  const lastStatus = useRef(status);
  useEffect(() => {
    const before = lastStatus.current;
    lastStatus.current = status;
    if (before !== "requested" || status === "requested") {
      return;
    }
    // The answer also changes the list, and an accepted request posts a ledger entry.
    for (const key of ["money-requests", "merchant-balances", "account-balances", "journal-entries", "trial-balance"]) {
      void queryClient.invalidateQueries({ queryKey: [key] });
    }
  }, [queryClient, status]);

  // The request changed while the question was still open. The dialog stays, so that it doesn't
  // vanish under the reader, but there is nothing left to cancel.
  const answeredMeanwhile = status !== undefined && status !== "requested" && cancel.isIdle;

  return (
    <section aria-labelledby="money-request-title" className="space-y-6">
      <Link to="/money-requests" className="text-sm text-sky-700 hover:underline dark:text-sky-400">
        ← All money requests
      </Link>

      {request === undefined && (
        <h1 id="money-request-title" className="sr-only">
          Money request detail
        </h1>
      )}
      {query.isPending && (
        <p role="status" className="p-8 text-center text-sm text-slate-500 dark:text-slate-400">
          Loading money request…
        </p>
      )}
      {cancel.isError && (
        <p role="alert" className={ALERT}>
          {cancel.error instanceof Error ? cancel.error.message : "The money request could not be cancelled."}
        </p>
      )}
      {cancel.isSuccess && (
        <p role="status" className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200">
          Money request cancelled.
        </p>
      )}
      {query.isError && (
        <p role="alert" className={ALERT}>
          {request !== undefined && "The request could not be reloaded, so what you see may be out of date. "}
          {query.error instanceof Error ? query.error.message : "The money request could not be loaded."}
        </p>
      )}

      {request !== undefined && (
        <div className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
          <div className="flex flex-wrap items-center gap-3">
            <h1 id="money-request-title" className="break-all font-mono text-lg font-semibold tracking-tight">
              {request.id}
            </h1>
            <MoneyRequestStatusBadge status={request.status} />
            {request.decline_code !== undefined && (
              <span className="text-xs font-medium text-red-600 dark:text-red-400">declined: {request.decline_code}</span>
            )}
          </div>
          <p className="mt-2 text-3xl font-semibold tabular-nums">
            {formatMinorUnits(request.amount_minor, request.currency)}
          </p>
          <dl className="mt-4 grid gap-x-6 gap-y-3 text-sm sm:grid-cols-2 lg:grid-cols-3">
            <Field label="Payer">
              <span className="break-all">{request.payer_handle}</span>
            </Field>
            <Field label="Memo">{request.memo !== undefined && <span className="break-words">{request.memo}</span>}</Field>
            <Field label="Currency">{request.currency}</Field>
            <Field label="Expires">
              <Timestamp value={request.expires_at} />
            </Field>
            <Field label="Resolved">
              {request.resolved_at !== undefined && <Timestamp value={request.resolved_at} />}
            </Field>
            <Field label="Rail reference">{request.rail_ref !== undefined && <Code>{request.rail_ref}</Code>}</Field>
            <Field label="Pending ledger entry">
              {request.entry_id !== undefined && <EntryLink entryId={request.entry_id} />}
            </Field>
            <Field label="Posted ledger entry">
              {request.posted_entry_id !== undefined && <EntryLink entryId={request.posted_entry_id} />}
            </Field>
            <Field label="Merchant">
              <Code>{request.merchant_id}</Code>
            </Field>
            <Field label="Created">
              <Timestamp value={request.created_at} />
            </Field>
            <Field label="Updated">
              <Timestamp value={request.updated_at} />
            </Field>
          </dl>

          {request.status === "requested" && (
            <div className="mt-4">
              <button
                type="button"
                className={BUTTON}
                disabled={cancel.isPending}
                onClick={() => {
                  cancel.reset();
                  setConfirmOpen(true);
                }}
              >
                {cancel.isPending ? "Cancelling…" : "Cancel request"}
              </button>
            </div>
          )}

          {request.status === "accepted" && (
            <div className="mt-4 space-y-3">
              <button type="button" className={BUTTON} disabled={download.isPending} onClick={() => download.mutate()}>
                {download.isPending ? "Downloading…" : "Download pacs.008"}
              </button>
              {download.isError && (
                <p role="alert" className={ALERT}>
                  {download.error instanceof Error ? download.error.message : "The bank message could not be downloaded."}
                </p>
              )}
            </div>
          )}
        </div>
      )}

      <Dialog open={confirmOpen} title="Cancel this money request?" onClose={() => setConfirmOpen(false)}>
        <p className="text-sm text-slate-600 dark:text-slate-400">
          The payer can no longer accept it afterwards. If the payer has just answered, that answer stands.
        </p>
        {answeredMeanwhile && (
          <p role="status" className="mt-3 rounded-md bg-amber-50 px-3 py-2 text-sm text-amber-900 dark:bg-amber-950 dark:text-amber-200">
            The request is {status} by now, so it can no longer be cancelled.
          </p>
        )}
        <div className="mt-5 flex justify-end gap-2">
          <button type="button" className={BUTTON} disabled={cancel.isPending} onClick={() => setConfirmOpen(false)}>
            {answeredMeanwhile ? "Close dialog" : "Keep request"}
          </button>
          <button
            type="button"
            className={PRIMARY_BUTTON}
            disabled={cancel.isPending || answeredMeanwhile}
            onClick={() => cancel.mutate()}
          >
            {cancel.isPending ? "Cancelling…" : "Cancel request"}
          </button>
        </div>
      </Dialog>
    </section>
  );
}

/** Saves a document the page already holds; a plain link would save an error answer as the file. */
function saveFile(content: Blob, name: string): void {
  const url = URL.createObjectURL(content);
  const link = document.createElement("a");
  link.href = url;
  link.download = name;
  document.body.append(link);
  link.click();
  link.remove();
  // Some browsers start the download only after this task, so the URL has to outlive it.
  setTimeout(() => URL.revokeObjectURL(url), 0);
}

function Field({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div>
      <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">{label}</dt>
      <dd className="mt-0.5">
        {children === false ? <span className="text-slate-500 dark:text-slate-400">—</span> : children}
      </dd>
    </div>
  );
}

function Code({ children }: { children: string }) {
  return <span className="break-all font-mono text-xs">{children}</span>;
}

function EntryLink({ entryId }: { entryId: string }) {
  return (
    <a
      href={`/ledger?entry=${encodeURIComponent(entryId)}`}
      className="break-all font-mono text-xs text-sky-700 hover:underline dark:text-sky-400"
    >
      {entryId}
    </a>
  );
}
