import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useId, useState } from "react";

import { api } from "../../api/client";
import { useApiNow, utcDate } from "../../api/clock";
import { CurrencyCodeValues } from "../../api/enums.generated";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import { DailyNetChart } from "./DailyNetChart";
import {
  dayNumber,
  isoDay,
  rangeError,
  reportsByCurrency,
  type CurrencyCode,
  type CurrencyReport,
  type DayRange,
} from "./dailySummary";
import { DelayBadge } from "./DelayBadge";

const DEFAULT_RANGE_DAYS = 30;
const CELL = "px-3 py-2 text-sm";
const CONTROL =
  "mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:hover:bg-slate-800";
const LABEL = "text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400";

interface Filters extends DayRange {
  currency: CurrencyCode | "";
}

/** The last 30 days up to and including the day of `now`. */
function defaultRange(now: Date): DayRange {
  const to = utcDate(now);
  return { from: isoDay(dayNumber(to) - (DEFAULT_RANGE_DAYS - 1)), to };
}

/**
 * The daily summary (`GET /v1/reports/daily_summary`): totals, a chart and a table per currency.
 *
 * The filters are sent by the button, not on every change, because a range is two fields: with
 * only one of them changed it is often reversed. Until the first submit the range follows the API
 * clock.
 */
export function ReportsPage() {
  const clock = useApiNow();
  const errorId = useId();
  const [fromChoice, setFromChoice] = useState<string | null>(null);
  const [toChoice, setToChoice] = useState<string | null>(null);
  const [currency, setCurrency] = useState<CurrencyCode | "">("");
  const [submitted, setSubmitted] = useState<Filters | null>(null);
  const [formError, setFormError] = useState<string | null>(null);

  const defaults = clock.now === null ? null : defaultRange(clock.now);
  const from = fromChoice ?? defaults?.from ?? "";
  const to = toChoice ?? defaults?.to ?? "";
  const filters: Filters | null = submitted ?? (defaults === null ? null : { ...defaults, currency: "" });

  const report = useQuery({
    queryKey: ["daily-summary", filters],
    enabled: filters !== null,
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const range = { from: filters?.from ?? "", to: filters?.to ?? "" };
      const { data, error, response } = await api.GET("/v1/reports/daily_summary", {
        params: {
          query: { ...range, currency: filters === null || filters.currency === "" ? undefined : filters.currency },
        },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/reports/daily_summary failed with ${response.status}`));
      }
      // The range travels with its rows: while a new range loads, the old rows stay on screen and
      // must not be drawn on the new axis.
      return { range, currencies: reportsByCurrency(data.data) };
    },
  });

  function submit(): void {
    const problem = rangeError({ from, to });
    setFormError(problem);
    if (problem !== null) {
      return;
    }
    setFromChoice(from);
    setToChoice(to);
    if (filters !== null && filters.from === from && filters.to === to && filters.currency === currency) {
      void report.refetch();
    }
    setSubmitted({ from, to, currency });
  }

  const loading = report.isPending || report.isPlaceholderData;

  return (
    <section aria-labelledby="reports-title" className="space-y-6">
      <div>
        <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
          <h1 id="reports-title" className="text-xl font-semibold tracking-tight">
            Reports
          </h1>
          <DelayBadge />
        </div>
        <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
          Payments, fees and refunds per UTC day. Net is gross minus fees and refunds. Each currency has its own totals.
        </p>
      </div>

      <form
        noValidate
        className="space-y-3"
        onSubmit={(event) => {
          event.preventDefault();
          submit();
        }}
      >
        <div className="flex flex-wrap items-end gap-3">
          <div>
            <label className="text-sm font-medium" htmlFor="report-from">
              From (UTC)
            </label>
            <input
              id="report-from"
              type="date"
              required
              value={from}
              aria-invalid={formError !== null}
              aria-describedby={formError === null ? undefined : errorId}
              onChange={(event) => {
                setFromChoice(event.target.value);
                setFormError(null);
              }}
              className={CONTROL}
            />
          </div>
          <div>
            <label className="text-sm font-medium" htmlFor="report-to">
              To (UTC)
            </label>
            <input
              id="report-to"
              type="date"
              required
              value={to}
              aria-invalid={formError !== null}
              aria-describedby={formError === null ? undefined : errorId}
              onChange={(event) => {
                setToChoice(event.target.value);
                setFormError(null);
              }}
              className={CONTROL}
            />
          </div>
          <div>
            <label className="text-sm font-medium" htmlFor="report-currency">
              Currency
            </label>
            <select
              id="report-currency"
              value={currency}
              onChange={(event) => setCurrency(event.target.value as CurrencyCode | "")}
              className={CONTROL}
            >
              <option value="">All</option>
              {CurrencyCodeValues.map((value) => (
                <option key={value} value={value}>
                  {value}
                </option>
              ))}
            </select>
          </div>
          <button type="submit" className={BUTTON}>
            Show report
          </button>
        </div>
        {formError !== null && (
          <p id={errorId} role="alert" className="text-sm text-red-700 dark:text-red-300">
            {formError}
          </p>
        )}
      </form>

      {report.isError ? (
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          {report.error instanceof Error ? report.error.message : "The report could not be loaded."}
        </p>
      ) : (
        <>
          <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
            {loading
              ? "Loading report…"
              : report.data.currencies.length === 0
                ? `No payments or refunds from ${report.data.range.from} to ${report.data.range.to}.`
                : `Showing ${report.data.range.from} to ${report.data.range.to}.`}
          </p>
          {report.data !== undefined && (
            <div aria-busy={loading} className={`space-y-6 ${loading ? "opacity-60" : ""}`}>
              {report.data.currencies.map((entry) => (
                <CurrencyBlock key={entry.currency} report={entry} range={report.data.range} />
              ))}
            </div>
          )}
        </>
      )}
    </section>
  );
}

function CurrencyBlock({ report, range }: { report: CurrencyReport; range: DayRange }) {
  const { currency, rows, totals } = report;
  const titleId = `report-${currency}-title`;
  const captionId = `report-${currency}-caption`;
  const money = (amountMinor: number): string => formatMinorUnits(amountMinor, currency);
  const count = (value: number): string => value.toLocaleString("en-CA");

  return (
    <section
      aria-labelledby={titleId}
      className="space-y-4 rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900"
    >
      <h2 id={titleId} className="text-base font-semibold">
        {currency}
      </h2>

      <dl className="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-6">
        {[
          { label: "Gross", value: money(totals.gross) },
          { label: "Fees", value: money(totals.fees) },
          { label: "Refunded", value: money(totals.refunds) },
          { label: "Net", value: money(totals.net) },
          { label: "Payments", value: count(totals.paymentsCount) },
          { label: "Refunds", value: count(totals.refundsCount) },
        ].map((total) => (
          <div key={total.label} className="min-w-0">
            <dt className={LABEL}>{total.label}</dt>
            <dd className="mt-0.5 break-words text-lg font-semibold">{total.value}</dd>
          </div>
        ))}
      </dl>

      <DailyNetChart currency={currency} rows={rows} range={range} />

      {/* A year has up to 366 rows. The box scrolls, and takes focus so the keyboard can scroll it. */}
      <div
        role="group"
        aria-labelledby={captionId}
        tabIndex={0}
        className="max-h-96 overflow-auto rounded-lg border border-slate-200 outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-800"
      >
        <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
          <caption id={captionId} className="sr-only">
            {currency} per day, oldest first. Days without payments or refunds are left out.
          </caption>
          <thead className="sticky top-0 bg-slate-50 dark:bg-slate-800">
            <tr>
              {["Date (UTC)", "Gross", "Fees", "Refunded", "Net", "Payments", "Refunds"].map((heading, index) => (
                <th
                  key={heading}
                  scope="col"
                  className={`${CELL} whitespace-nowrap font-medium text-slate-600 dark:text-slate-300 ${index === 0 ? "text-left" : "text-right"}`}
                >
                  {heading}
                </th>
              ))}
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
            {rows.map((row) => (
              <tr key={row.date}>
                <th scope="row" className={`${CELL} whitespace-nowrap text-left font-normal tabular-nums`}>
                  {row.date}
                </th>
                {[
                  money(row.gross_minor),
                  money(row.fees_minor),
                  money(row.refunds_minor),
                  money(row.net_minor),
                  count(row.payments_count),
                  count(row.refunds_count),
                ].map((value, index) => (
                  <td key={index} className={`${CELL} whitespace-nowrap text-right tabular-nums`}>
                    {value}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}
