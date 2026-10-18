import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { CurrencyCodeValues, PayoutScheduleModeValues, PayoutStatusValues } from "../../api/enums.generated";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { Dialog } from "../../components/Dialog";
import { Timestamp } from "../../components/Timestamp";

type PayoutScheduleMode = components["schemas"]["PayoutScheduleMode"];
type PayoutStatus = components["schemas"]["PayoutStatus"];

const PAGE_SIZE = 10;
const CELL = "px-3 py-2 text-sm";
const INPUT =
  "mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const SMALL_BUTTON =
  "rounded-md border border-slate-300 px-2 py-1 text-xs font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";

const STATUS_STYLES: Record<PayoutStatus, string> = {
  pending: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  in_transit: "bg-sky-100 text-sky-900 dark:bg-sky-950 dark:text-sky-200",
  paid: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  failed: "bg-red-100 text-red-900 dark:bg-red-950 dark:text-red-200",
};

/**
 * FR-1.29's payouts page: the payout list with status and currency filters, a detail drawer, and
 * the payout schedule (`GET`/`PUT /v1/payout_schedule`).
 */
export function PayoutsPage() {
  const queryClient = useQueryClient();
  const [cursorStack, setCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [statusFilter, setStatusFilter] = useState<PayoutStatus | "">("");
  const [currencyFilter, setCurrencyFilter] = useState("");
  const [detailId, setDetailId] = useState<string | null>(null);
  const [scheduleOpen, setScheduleOpen] = useState(false);
  const [scheduleMode, setScheduleMode] = useState<PayoutScheduleMode>("daily");
  const [scheduleHour, setScheduleHour] = useState(6);
  const [status, setStatus] = useState<string | null>(null);

  const cursor = cursorStack.at(-1);

  const payouts = useQuery({
    queryKey: ["payouts", { cursor, status: statusFilter, currency: currencyFilter }],
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/payouts", {
        params: {
          query: {
            limit: PAGE_SIZE,
            cursor,
            status: statusFilter === "" ? undefined : statusFilter,
            currency: currencyFilter === "" ? undefined : (currencyFilter as components["schemas"]["CurrencyCode"]),
          },
        },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/payouts failed with ${response.status}`));
      }
      return data;
    },
  });

  const detail = useQuery({
    queryKey: ["payout", detailId],
    enabled: detailId !== null,
    queryFn: async () => {
      const payoutId = detailId ?? "";
      const { data, error, response } = await api.GET("/v1/payouts/{id}", { params: { path: { id: payoutId } } });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/payouts/${payoutId} failed with ${response.status}`));
      }
      return data;
    },
  });

  const schedule = useQuery({
    queryKey: ["payout-schedule"],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/payout_schedule");
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/payout_schedule failed with ${response.status}`));
      }
      return data;
    },
  });

  const updateSchedule = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.PUT("/v1/payout_schedule", {
        params: { header: { "Idempotency-Key": newIdempotencyKey() } },
        body: { mode: scheduleMode, hour_utc: scheduleMode === "daily" ? scheduleHour : undefined },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `PUT /v1/payout_schedule failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (updated) => {
      void queryClient.invalidateQueries({ queryKey: ["payout-schedule"] });
      setScheduleOpen(false);
      setStatus(
        updated.mode === "daily"
          ? `Payout schedule set to daily at ${String(updated.hour_utc).padStart(2, "0")}:00 UTC.`
          : "Payout schedule set to manual.",
      );
    },
  });

  function openSchedule(): void {
    if (schedule.data !== undefined) {
      setScheduleMode(schedule.data.mode);
      setScheduleHour(schedule.data.hour_utc ?? 6);
    }
    updateSchedule.reset();
    setScheduleOpen(true);
  }

  const rows = payouts.data?.data ?? [];
  const nextCursor = payouts.data?.next_cursor ?? null;

  return (
    <section aria-labelledby="payouts-title" className="space-y-6">
      <div>
        <h1 id="payouts-title" className="text-xl font-semibold tracking-tight">
          Payouts
        </h1>
        <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
          Payouts move the merchant's available balance to the bank rail. Pending funds are never
          included, and a payout leaves the account as an ENCUMBERED hold until the rail confirms it.
        </p>
      </div>

      <section aria-labelledby="schedule-title" className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h2 id="schedule-title" className="text-base font-semibold">
            Payout schedule
          </h2>
          <button type="button" className={BUTTON} onClick={openSchedule} disabled={schedule.data === undefined}>
            Edit schedule
          </button>
        </div>
        {schedule.isPending ? (
          <p role="status" className="mt-2 text-sm text-slate-500 dark:text-slate-400">
            Loading schedule…
          </p>
        ) : schedule.isError ? (
          <p role="alert" className="mt-2 text-sm text-red-700 dark:text-red-300">
            {schedule.error instanceof Error ? schedule.error.message : "The schedule could not be loaded."}
          </p>
        ) : (
          <p className="mt-2 text-sm text-slate-600 dark:text-slate-400">
            {schedule.data.mode === "daily"
              ? `Daily at ${String(schedule.data.hour_utc ?? 0).padStart(2, "0")}:00 UTC`
              : "Manual"}{" "}
            · updated <Timestamp value={schedule.data.updated_at} />
          </p>
        )}
      </section>

      {status !== null && (
        <p role="status" className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200">
          {status}
        </p>
      )}

      <div className="flex flex-wrap gap-3">
        <div>
          <label className="text-sm font-medium" htmlFor="payout-status-filter">
            Status
          </label>
          <select
            id="payout-status-filter"
            value={statusFilter}
            onChange={(event) => {
              setStatusFilter(event.target.value as PayoutStatus | "");
              setCursorStack([undefined]);
            }}
            className="mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
          >
            <option value="">All</option>
            {PayoutStatusValues.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </div>
        <div>
          <label className="text-sm font-medium" htmlFor="payout-currency-filter">
            Currency
          </label>
          <select
            id="payout-currency-filter"
            value={currencyFilter}
            onChange={(event) => {
              setCurrencyFilter(event.target.value);
              setCursorStack([undefined]);
            }}
            className="mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
          >
            <option value="">All</option>
            {CurrencyCodeValues.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </div>
      </div>

      {payouts.isError && (
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          {payouts.error instanceof Error ? payouts.error.message : "The payouts could not be loaded."}
        </p>
      )}

      <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
        <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
          <caption className="sr-only">Payouts newest first</caption>
          <thead className="bg-slate-50 dark:bg-slate-800/50">
            <tr>
              {["Payout", "Amount", "Currency", "Status", "Payout date", "Created", "Actions"].map((heading) => (
                <th key={heading} scope="col" className={`${CELL} text-left font-medium text-slate-600 dark:text-slate-300`}>
                  {heading}
                </th>
              ))}
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
            {rows.map((payout) => (
              <tr key={payout.id}>
                <th scope="row" className={`${CELL} text-left font-mono text-xs font-normal`}>
                  {payout.id}
                </th>
                <td className={`${CELL} tabular-nums`}>{formatMinorUnits(payout.amount_minor, payout.currency)}</td>
                <td className={CELL}>{payout.currency}</td>
                <td className={CELL}>
                  <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${STATUS_STYLES[payout.status]}`}>
                    {payout.status}
                  </span>
                </td>
                <td className={CELL}>{payout.payout_date}</td>
                <td className={CELL}>
                  <Timestamp value={payout.created_at} />
                </td>
                <td className={`${CELL} whitespace-nowrap`}>
                  <button type="button" className={SMALL_BUTTON} onClick={() => setDetailId(payout.id)}>
                    View details
                  </button>
                </td>
              </tr>
            ))}
            {rows.length === 0 && (
              <tr>
                <td colSpan={7} className={`${CELL} text-center text-slate-500 dark:text-slate-400`}>
                  {payouts.isPending ? "Loading payouts…" : "No payouts match these filters."}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>

      <div className="flex flex-wrap items-center justify-between gap-3">
        <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
          {payouts.isPending ? "Loading…" : `${rows.length} on this page${payouts.isFetching ? " · refreshing" : ""}`}
        </p>
        <div className="flex items-center gap-2">
          <button
            type="button"
            className={BUTTON}
            disabled={cursorStack.length === 1 || payouts.isFetching}
            onClick={() => setCursorStack((stack) => stack.slice(0, -1))}
          >
            Previous
          </button>
          <span className="text-sm">Page {cursorStack.length}</span>
          <button
            type="button"
            className={BUTTON}
            disabled={nextCursor === null || payouts.isFetching}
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

      <Dialog open={detailId !== null} title="Payout detail" onClose={() => setDetailId(null)} variant="drawer">
        {detail.isPending ? (
          <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
            Loading payout…
          </p>
        ) : detail.isError ? (
          <p role="alert" className="text-sm text-red-700 dark:text-red-300">
            {detail.error instanceof Error ? detail.error.message : "The payout could not be loaded."}
          </p>
        ) : (
          <dl className="space-y-3 text-sm">
            <div>
              <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">Amount</dt>
              <dd className="mt-0.5 text-lg font-semibold tabular-nums">
                {formatMinorUnits(detail.data.amount_minor, detail.data.currency)}
              </dd>
            </div>
            <div>
              <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">Status</dt>
              <dd className="mt-0.5">
                <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${STATUS_STYLES[detail.data.status]}`}>
                  {detail.data.status}
                </span>
              </dd>
            </div>
            <div>
              <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">Payout date</dt>
              <dd className="mt-0.5">{detail.data.payout_date}</dd>
            </div>
            <div>
              <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">Processor reference</dt>
              <dd className="mt-0.5 break-all font-mono text-xs">
                {detail.data.processor_ref ?? <span className="text-slate-500 dark:text-slate-400">—</span>}
              </dd>
            </div>
            <div>
              <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">Ledger entry</dt>
              <dd className="mt-0.5 break-all font-mono text-xs">
                {detail.data.entry_id !== undefined ? (
                  <a href={`/ledger?entry=${encodeURIComponent(detail.data.entry_id)}`} className="text-sky-700 hover:underline dark:text-sky-400">
                    {detail.data.entry_id}
                  </a>
                ) : (
                  <span className="text-slate-500 dark:text-slate-400">—</span>
                )}
              </dd>
            </div>
            <div>
              <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">Created</dt>
              <dd className="mt-0.5">
                <Timestamp value={detail.data.created_at} />
              </dd>
            </div>
            {detail.data.paid_at !== undefined && (
              <div>
                <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">Paid</dt>
                <dd className="mt-0.5">
                  <Timestamp value={detail.data.paid_at} />
                </dd>
              </div>
            )}
            {detail.data.failure_code !== undefined && (
              <div>
                <dt className="text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400">Failure</dt>
                <dd className="mt-0.5 text-red-700 dark:text-red-300">{detail.data.failure_code}</dd>
              </div>
            )}
          </dl>
        )}
      </Dialog>

      <Dialog
        open={scheduleOpen}
        title="Payout schedule"
        onClose={() => {
          setScheduleOpen(false);
          updateSchedule.reset();
        }}
      >
        <form
          onSubmit={(event) => {
            event.preventDefault();
            updateSchedule.mutate();
          }}
        >
          <label htmlFor="schedule-mode" className="block text-sm font-medium">
            Mode
          </label>
          <select
            id="schedule-mode"
            value={scheduleMode}
            onChange={(event) => setScheduleMode(event.target.value as PayoutScheduleMode)}
            className={INPUT}
          >
            {PayoutScheduleModeValues.map((mode) => (
              <option key={mode} value={mode}>
                {mode}
              </option>
            ))}
          </select>
          <label htmlFor="schedule-hour" className="mt-4 block text-sm font-medium">
            Hour (UTC)
          </label>
          <input
            id="schedule-hour"
            type="number"
            min={0}
            max={23}
            required={scheduleMode === "daily"}
            disabled={scheduleMode !== "daily"}
            value={scheduleHour}
            onChange={(event) => setScheduleHour(Number.parseInt(event.target.value, 10) || 0)}
            className={`${INPUT} disabled:opacity-50`}
          />
          {updateSchedule.isError && (
            <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
              {updateSchedule.error instanceof Error ? updateSchedule.error.message : "The schedule could not be updated."}
            </p>
          )}
          <div className="mt-5 flex justify-end gap-2">
            <button
              type="button"
              className={BUTTON}
              onClick={() => {
                setScheduleOpen(false);
                updateSchedule.reset();
              }}
            >
              Cancel
            </button>
            <button type="submit" className="rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white" disabled={updateSchedule.isPending}>
              {updateSchedule.isPending ? "Saving…" : "Save schedule"}
            </button>
          </div>
        </form>
      </Dialog>
    </section>
  );
}
