import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { flexRender, getCoreRowModel, useReactTable, type ColumnDef } from "@tanstack/react-table";
import { useMemo, useState } from "react";

import { api } from "../../api/client";
import { endOfUtcDay, toLocalDateTimeInput, useApiNow } from "../../api/clock";
import { CurrencyCodeValues, PaymentIntentStateValues } from "../../api/enums.generated";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { IntentStateBadge } from "../../components/IntentStateBadge";
import { ReviewStatusBadge } from "../../components/ReviewStatusBadge";
import { Timestamp } from "../../components/Timestamp";

type PaymentIntent = components["schemas"]["PaymentIntent"];
type PaymentIntentState = components["schemas"]["PaymentIntentState"];

const PAGE_SIZE = 10;

const CELL = "px-3 py-2 text-sm";

/**
 * The payments list: the contract's `GET /v1/payment_intents` with status and currency filters
 * and cursor pagination. The table is TanStack Table; the page only ever echoes `next_cursor`.
 *
 * In demo mode the created-to filter defaults to the end of the API's current UTC business day,
 * because the simulated clock is the demo's "now". The upper bound is the day's end rather than
 * the exact instant, so a payment created moments later is never filtered out.
 */
export function PaymentsPage() {
  const clock = useApiNow();
  const [cursorStack, setCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [status, setStatus] = useState<PaymentIntentState | "">("");
  const [currency, setCurrency] = useState<string>("");
  const [createdFrom, setCreatedFrom] = useState("");
  const [createdToChoice, setCreatedToChoice] = useState<string | null>(null);
  const [searchInput, setSearchInput] = useState("");
  const [search, setSearch] = useState("");

  const cursor = cursorStack.at(-1);
  const createdFromInstant = createdFrom === "" ? undefined : new Date(createdFrom).toISOString();
  const defaultCreatedTo =
    clock.now === null ? "" : toLocalDateTimeInput(endOfUtcDay(clock.now), { seconds: false });
  const createdTo = createdToChoice ?? defaultCreatedTo;
  const createdToInstant = createdTo === "" ? undefined : new Date(createdTo).toISOString();

  const intents = useQuery({
    queryKey: ["payment-intents", { cursor, status, currency, createdFromInstant, createdToInstant, search }],
    placeholderData: keepPreviousData,
    // The default created-to comes from the API clock, which resolves a moment after the
    // session does. Fetching before it is known would request the same page twice — once without
    // the filter and once with it — and `keepPreviousData` would show the first answer while the
    // second request is in flight, leaving the pager disabled and dropping a click that lands in
    // between. Waiting for the clock keeps one request per page and one settled state per filter.
    enabled: clock.now !== null,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/payment_intents", {
        params: {
          query: {
            limit: PAGE_SIZE,
            cursor,
            status: status === "" ? undefined : status,
            currency: currency === "" ? undefined : (currency as components["schemas"]["CurrencyCode"]),
            created_from: createdFromInstant,
            created_to: createdToInstant,
            q: search === "" ? undefined : search,
          },
        },
      });
      if (error !== undefined || data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/payment_intents failed with ${response.status}`));
      }
      return data;
    },
  });

  const columns = useMemo<ColumnDef<PaymentIntent>[]>(
    () => [
      {
        header: "Payment",
        accessorKey: "id",
        cell: ({ row }) => (
          <Link
            to="/payments/$paymentIntentId"
            params={{ paymentIntentId: row.original.id }}
            className="font-mono text-xs text-sky-700 hover:underline focus-visible:ring-2 focus-visible:ring-sky-500 dark:text-sky-400"
          >
            {row.original.id}
          </Link>
        ),
      },
      {
        header: "Amount",
        id: "amount",
        accessorFn: (intent) => intent.amount_minor,
        cell: ({ row }) => (
          <span className="tabular-nums">{formatMinorUnits(row.original.amount_minor, row.original.currency)}</span>
        ),
      },
      { header: "Currency", accessorKey: "currency" },
      {
        header: "Status",
        accessorKey: "state",
        cell: ({ row }) => (
          <span className="inline-flex flex-wrap gap-1">
            <IntentStateBadge state={row.original.state} />
            {row.original.review_status === "pending" && <ReviewStatusBadge status="pending" />}
          </span>
        ),
      },
      {
        header: "Refunded",
        id: "refunds",
        cell: ({ row }) =>
          row.original.refunds.total_minor === 0 ? (
            <span className="text-slate-500 dark:text-slate-400">—</span>
          ) : (
            <span className="tabular-nums">
              {formatMinorUnits(row.original.refunds.total_minor, row.original.currency)}
            </span>
          ),
      },
      { header: "Created", accessorKey: "created_at", cell: ({ row }) => <Timestamp value={row.original.created_at} /> },
    ],
    [],
  );

  const rows = intents.data?.data ?? [];
  const nextCursor = intents.data?.next_cursor ?? null;
  const page = cursorStack.length;

  // TanStack Table's useReactTable returns functions the React Compiler lint rule cannot verify
  // for memoization. The table state is local to this component and read in the same render pass,
  // so the warning is suppressed deliberately rather than restructuring for the compiler.
  // eslint-disable-next-line react-hooks/incompatible-library
  const table = useReactTable({
    data: rows,
    columns,
    getCoreRowModel: getCoreRowModel(),
  });

  function applyFilter(update: () => void): void {
    update();
    setCursorStack([undefined]);
  }

  return (
    <section aria-labelledby="payments-title" className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 id="payments-title" className="text-xl font-semibold tracking-tight">
            Payments
          </h1>
          <p className="mt-1 text-sm text-slate-600 dark:text-slate-400">
            Payment intents newest first, filtered and paged through the cursor in the response.
          </p>
        </div>
        <form
          className="flex flex-wrap items-end gap-3"
          onSubmit={(event) => {
            event.preventDefault();
            applyFilter(() => setSearch(searchInput.trim()));
          }}
        >
          <div className="min-w-56 flex-1">
            <label className="text-sm font-medium" htmlFor="payments-search">
              Search
            </label>
            <input
              id="payments-search"
              type="search"
              value={searchInput}
              onChange={(event) => setSearchInput(event.target.value)}
              placeholder="Payment id or description"
              className="mt-1 block w-full rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
            />
          </div>
          <button
            type="submit"
            className="rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:hover:bg-slate-800"
          >
            Search
          </button>
          {(search !== "" || searchInput !== "") && (
            <button
              type="button"
              className="rounded-md px-3 py-1.5 text-sm font-medium text-sky-700 outline-none hover:underline focus-visible:ring-2 focus-visible:ring-sky-500 dark:text-sky-400"
              onClick={() => {
                setSearchInput("");
                applyFilter(() => setSearch(""));
              }}
            >
              Clear search
            </button>
          )}
        </form>

        <div className="flex flex-wrap gap-3">
          <div>
            <label className="text-sm font-medium" htmlFor="status-filter">
              Status
            </label>
            <select
              id="status-filter"
              className="mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
              value={status}
              onChange={(event) => {
                const value = event.target.value as PaymentIntentState | "";
                applyFilter(() => setStatus(value));
              }}
            >
              <option value="">All</option>
              {PaymentIntentStateValues.map((value) => (
                <option key={value} value={value}>
                  {value}
                </option>
              ))}
            </select>
          </div>
          <div>
            <label className="text-sm font-medium" htmlFor="currency-filter">
              Currency
            </label>
            <select
              id="currency-filter"
              className="mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
              value={currency}
              onChange={(event) => {
                const value = event.target.value;
                applyFilter(() => setCurrency(value));
              }}
            >
              <option value="">All</option>
              {CurrencyCodeValues.map((value) => (
                <option key={value} value={value}>
                  {value}
                </option>
              ))}
            </select>
          </div>
          <div>
            <label className="text-sm font-medium" htmlFor="created-from">
              Created from
            </label>
            <input
              id="created-from"
              type="datetime-local"
              value={createdFrom}
              onChange={(event) => applyFilter(() => setCreatedFrom(event.target.value))}
              className="mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
            />
          </div>
          <div>
            <label className="text-sm font-medium" htmlFor="created-to">
              Created to
            </label>
            <input
              id="created-to"
              type="datetime-local"
              value={createdTo}
              onChange={(event) => applyFilter(() => setCreatedToChoice(event.target.value))}
              className="mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
            />
          </div>
        </div>
      </div>

      {intents.isError && (
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          {intents.error instanceof Error ? intents.error.message : "The payments list could not be loaded."}
        </p>
      )}

      <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
        <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
          <thead className="bg-slate-50 dark:bg-slate-800/50">
            {table.getHeaderGroups().map((headerGroup) => (
              <tr key={headerGroup.id}>
                {headerGroup.headers.map((header) => (
                  <th key={header.id} scope="col" className={`${CELL} text-left font-medium text-slate-600 dark:text-slate-300`}>
                    {flexRender(header.column.columnDef.header, header.getContext())}
                  </th>
                ))}
              </tr>
            ))}
          </thead>
          <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
            {table.getRowModel().rows.map((row) => (
              <tr key={row.id}>
                {row.getVisibleCells().map((cell) => (
                  <td key={cell.id} className={CELL}>
                    {flexRender(cell.column.columnDef.cell, cell.getContext())}
                  </td>
                ))}
              </tr>
            ))}
            {table.getRowModel().rows.length === 0 && (
              <tr>
                <td colSpan={columns.length} className={`${CELL} text-center text-slate-500 dark:text-slate-400`}>
                  {intents.isPending ? "Loading payment intents…" : "No payment intents match these filters."}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>

      <div className="flex flex-wrap items-center justify-between gap-3">
        <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
          {intents.isPending
            ? "Loading…"
            : `${table.getRowModel().rows.length} on this page${intents.isFetching ? " · refreshing" : ""}`}
        </p>
        <div className="flex items-center gap-2">
          <button
            type="button"
            disabled={page === 1 || intents.isFetching}
            onClick={() => setCursorStack((stack) => stack.slice(0, -1))}
            className="rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800"
          >
            Previous
          </button>
          <span className="text-sm">Page {page}</span>
          <button
            type="button"
            disabled={nextCursor === null || intents.isFetching}
            onClick={() => {
              if (nextCursor !== null) {
                setCursorStack((stack) => [...stack, nextCursor]);
              }
            }}
            className="rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800"
          >
            Next
          </button>
        </div>
      </div>
    </section>
  );
}
