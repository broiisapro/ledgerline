import { keepPreviousData, useIsMutating, useQuery } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { useState } from "react";

import { api } from "../../api/client";
import { MoneyRequestStatusValues } from "../../api/enums.generated";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { Dialog } from "../../components/Dialog";
import { MoneyRequestStatusBadge } from "../../components/MoneyRequestStatusBadge";
import { Timestamp } from "../../components/Timestamp";
import { CreateMoneyRequestForm, createMoneyRequestKey } from "./CreateMoneyRequestForm";

type MoneyRequest = components["schemas"]["MoneyRequest"];
type MoneyRequestStatus = components["schemas"]["MoneyRequestStatus"];

const PAGE_SIZE = 10;
const CELL = "px-3 py-2 text-sm";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";
const LINK =
  "font-mono text-xs text-sky-700 hover:underline focus-visible:ring-2 focus-visible:ring-sky-500 dark:text-sky-400";

/** The merchant's money requests, newest first, and the dialog that sends a new one. */
export function MoneyRequestsPage() {
  const [cursorStack, setCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [status, setStatus] = useState<MoneyRequestStatus | "">("");
  const [createOpen, setCreateOpen] = useState(false);
  const [created, setCreated] = useState<MoneyRequest | null>(null);

  const sending = useIsMutating({ mutationKey: createMoneyRequestKey }) > 0;

  const cursor = cursorStack.at(-1);

  const requests = useQuery({
    queryKey: ["money-requests", { cursor, status }],
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/money_requests", {
        params: { query: { limit: PAGE_SIZE, cursor, status: status === "" ? undefined : status } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/money_requests failed with ${response.status}`));
      }
      return data;
    },
  });
  const rows = requests.data?.data;
  const nextCursor = requests.data?.next_cursor ?? null;

  return (
    <section aria-labelledby="money-requests-title" className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 id="money-requests-title" className="text-xl font-semibold tracking-tight">
            Money requests
          </h1>
          <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
            Ask a payer for Canadian dollars over the simulated bank rail. The payer accepts or
            declines, or the request expires.
          </p>
        </div>
        <button type="button" className={PRIMARY_BUTTON} onClick={() => setCreateOpen(true)}>
          New request
        </button>
      </div>

      {created !== null && (
        <p role="status" className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200">
          Asked {created.payer_handle} for {formatMinorUnits(created.amount_minor, created.currency)}.{" "}
          <Link
            to="/money-requests/$moneyRequestId"
            params={{ moneyRequestId: created.id }}
            className="underline focus-visible:ring-2 focus-visible:ring-sky-500"
          >
            View the request
          </Link>
        </p>
      )}

      <div>
        <label className="text-sm font-medium" htmlFor="money-request-status-filter">
          Status
        </label>
        <select
          id="money-request-status-filter"
          value={status}
          onChange={(event) => {
            setStatus(event.target.value as MoneyRequestStatus | "");
            setCursorStack([undefined]);
          }}
          className="mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
        >
          <option value="">All</option>
          {MoneyRequestStatusValues.map((value) => (
            <option key={value} value={value}>
              {value}
            </option>
          ))}
        </select>
      </div>

      {requests.isError && (
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          {requests.error instanceof Error ? requests.error.message : "The money requests could not be loaded."}
        </p>
      )}

      {rows !== undefined && (
        <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
          <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
            <caption className="sr-only">Money requests, newest first</caption>
            <thead className="bg-slate-50 dark:bg-slate-800/50">
              <tr>
                {["Request", "Status", "Payer", "Amount", "Memo", "Expires"].map((heading) => (
                  <th key={heading} scope="col" className={`${CELL} text-left font-medium text-slate-600 dark:text-slate-300`}>
                    {heading}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
              {rows.map((request) => (
                <tr key={request.id}>
                  <td className={CELL}>
                    <Link to="/money-requests/$moneyRequestId" params={{ moneyRequestId: request.id }} className={LINK}>
                      {request.id}
                    </Link>
                  </td>
                  <td className={CELL}>
                    <MoneyRequestStatusBadge status={request.status} />
                  </td>
                  <td className={`${CELL} break-all`}>{request.payer_handle}</td>
                  <td className={`${CELL} tabular-nums`}>{formatMinorUnits(request.amount_minor, request.currency)}</td>
                  <td className={`${CELL} break-words`}>
                    {request.memo ?? <span className="text-slate-500 dark:text-slate-400">—</span>}
                  </td>
                  <td className={CELL}>
                    <Timestamp value={request.expires_at} />
                  </td>
                </tr>
              ))}
              {rows.length === 0 && (
                <tr>
                  <td colSpan={6} className={`${CELL} text-center text-slate-500 dark:text-slate-400`}>
                    {status === "" ? "No money requests yet." : "No money requests have this status."}
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      )}

      <div className="flex flex-wrap items-center justify-between gap-3">
        <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
          {requests.isPending
            ? "Loading money requests…"
            : rows === undefined
              ? ""
              : `${rows.length} on this page${requests.isFetching ? " · refreshing" : ""}`}
        </p>
        <div className="flex items-center gap-2">
          <button
            type="button"
            className={BUTTON}
            disabled={cursorStack.length === 1 || requests.isFetching}
            onClick={() => setCursorStack((stack) => stack.slice(0, -1))}
          >
            Previous
          </button>
          <span className="text-sm">Page {cursorStack.length}</span>
          <button
            type="button"
            className={BUTTON}
            disabled={nextCursor === null || requests.isFetching}
            onClick={() => {
              if (nextCursor !== null) {
                setCursorStack((stack) => [...stack, nextCursor]);
              }
            }}
          >
            Next
          </button>
        </div>
      </div>

      <Dialog
        open={createOpen}
        title="New money request"
        onClose={() => {
          // Closing while the request is sent would hide whether it worked.
          if (!sending) {
            setCreateOpen(false);
          }
        }}
      >
        <CreateMoneyRequestForm
          onCancel={() => setCreateOpen(false)}
          onCreated={(request) => {
            setCreated(request);
            setCursorStack([undefined]);
            setCreateOpen(false);
          }}
        />
      </Dialog>
    </section>
  );
}
