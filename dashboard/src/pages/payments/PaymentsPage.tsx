import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { flexRender, getCoreRowModel, useReactTable, type ColumnDef } from "@tanstack/react-table";
import { useMemo, useState } from "react";

import { api } from "../../api/client";
import { CurrencyCodeValues, PaymentIntentStateValues } from "../../api/enums.generated";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";

type PaymentIntent = components["schemas"]["PaymentIntent"];
type PaymentIntentState = components["schemas"]["PaymentIntentState"];

const PAGE_SIZE = 10;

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

const CELL = "px-3 py-2 text-sm";

/**
 * The payments list: the contract's `GET /v1/payment_intents` with status and currency filters
 * and cursor pagination. The table is TanStack Table; the page only ever echoes `next_cursor`.
 */
export function PaymentsPage() {
  const [cursorStack, setCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [status, setStatus] = useState<PaymentIntentState | "">("");
  const [currency, setCurrency] = useState<string>("");

  const cursor = cursorStack.at(-1);

  const intents = useQuery({
    queryKey: ["payment-intents", { cursor, status, currency }],
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/payment_intents", {
        params: {
          query: {
            limit: PAGE_SIZE,
            cursor,
            status: status === "" ? undefined : status,
            currency: currency === "" ? undefined : (currency as components["schemas"]["CurrencyCode"]),
          },
        },
      });
      if (error !== undefined || data === undefined) {
        throw new Error(`GET /v1/payment_intents failed with ${response.status}`);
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
          <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${STATE_STYLES[row.original.state]}`}>
            {row.original.state}
          </span>
        ),
      },
      {
        header: "Refunded",
        id: "refunds",
        cell: ({ row }) =>
          row.original.refunds.total_minor === 0 ? (
            <span className="text-slate-400">—</span>
          ) : (
            <span className="tabular-nums">
              {formatMinorUnits(row.original.refunds.total_minor, row.original.currency)}
            </span>
          ),
      },
      { header: "Created (UTC)", accessorKey: "created_at" },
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
                <td colSpan={columns.length} className={`${CELL} text-center text-slate-500`}>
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
