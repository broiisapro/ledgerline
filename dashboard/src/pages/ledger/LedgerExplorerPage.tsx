import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { flexRender, getCoreRowModel, useReactTable, type ColumnDef } from "@tanstack/react-table";
import { Link, useSearch } from "@tanstack/react-router";
import { useId, useMemo, useState } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { AsOfPicker } from "../../components/AsOfPicker";
import { BalanceSummary } from "../../components/BalanceSummary";
import { Dialog } from "../../components/Dialog";
import { PostingsTable, type AccountIndex } from "../../components/PostingsTable";
import { Timestamp } from "../../components/Timestamp";

type Account = components["schemas"]["Account"];
type JournalEntry = components["schemas"]["JournalEntry"];

const PAGE_SIZE = 10;
const CELL = "px-3 py-2 text-sm";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const SMALL_BUTTON =
  "rounded-md border border-slate-300 px-2 py-1 text-xs font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";

/**
 * FR-1.29's ledger explorer: the accounts table (newest first, cursor-paginated), per-account
 * balances with an as-of picker, journal entries with expandable postings and a reverse action
 * behind a confirmation dialog that requires a reason, and the trial balance with its visible
 * all-zero indicator.
 */
export function LedgerExplorerPage() {
  const queryClient = useQueryClient();
  const reasonId = useId();
  const { entry: linkedEntryId } = useSearch({ from: "/ledger" });

  const [accountCursorStack, setAccountCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [entryCursorStack, setEntryCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [selectedAccount, setSelectedAccount] = useState<Account | null>(null);
  const [balancesAsOf, setBalancesAsOf] = useState("");
  const [reversing, setReversing] = useState<JournalEntry | null>(null);
  const [reason, setReason] = useState("");
  const [reversedStatus, setReversedStatus] = useState<string | null>(null);

  const accountCursor = accountCursorStack.at(-1);
  const entryCursor = entryCursorStack.at(-1);
  const balancesAsOfInstant = balancesAsOf === "" ? undefined : new Date(balancesAsOf).toISOString();

  const accounts = useQuery({
    queryKey: ["ledger-accounts", { cursor: accountCursor }],
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/ledger/accounts", {
        params: { query: { limit: PAGE_SIZE, cursor: accountCursor } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/ledger/accounts failed with ${response.status}`));
      }
      return data;
    },
  });
  const accountRows = useMemo(() => accounts.data?.data ?? [], [accounts.data]);
  const accountsById: AccountIndex = useMemo(
    () => new Map(accountRows.map((account) => [account.id, account])),
    [accountRows],
  );

  /** `/ledger?entry=je_…`, linked from payouts and reconciliation, pins one entry with its postings. */
  const linkedEntry = useQuery({
    queryKey: ["journal-entry", linkedEntryId ?? "none"],
    enabled: linkedEntryId !== undefined,
    queryFn: async () => {
      if (linkedEntryId === undefined) {
        throw new Error("no linked entry id");
      }
      const { data, error, response } = await api.GET("/v1/ledger/entries/{id}", {
        params: { path: { id: linkedEntryId } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/ledger/entries/${linkedEntryId} failed with ${response.status}`));
      }
      return data;
    },
  });

  const selectedBalances = useQuery({
    queryKey: ["account-balances", selectedAccount?.id ?? "none", balancesAsOfInstant ?? "current"],
    enabled: selectedAccount !== null,
    queryFn: async () => {
      const accountId = selectedAccount?.id ?? "";
      const { data, error, response } = await api.GET("/v1/ledger/accounts/{id}/balances", {
        params: { path: { id: accountId }, query: { as_of: balancesAsOfInstant } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/ledger/accounts/${accountId}/balances failed with ${response.status}`));
      }
      return data;
    },
  });

  const entries = useQuery({
    queryKey: ["journal-entries", { cursor: entryCursor, accountId: selectedAccount?.id ?? null }],
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/ledger/entries", {
        params: {
          query: {
            limit: PAGE_SIZE,
            cursor: entryCursor,
            account_id: selectedAccount?.id,
          },
        },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/ledger/entries failed with ${response.status}`));
      }
      return data;
    },
  });

  const trial = useQuery({
    queryKey: ["trial-balance"],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/ledger/trial_balance");
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/ledger/trial_balance failed with ${response.status}`));
      }
      return data;
    },
  });

  const reverse = useMutation({
    mutationFn: async (variables: { entryId: string; reason: string }) => {
      const { data, error, response } = await api.POST("/v1/ledger/entries/{id}/reverse", {
        params: {
          path: { id: variables.entryId },
          header: { "Idempotency-Key": newIdempotencyKey() },
        },
        body: { reason: variables.reason },
      });
      if (data === undefined) {
        throw new Error(
          problemDetail(error, `POST /v1/ledger/entries/${variables.entryId}/reverse failed with ${response.status}`),
        );
      }
      return data;
    },
    onSuccess: (reversal, variables) => {
      void queryClient.invalidateQueries({ queryKey: ["journal-entries"] });
      void queryClient.invalidateQueries({ queryKey: ["trial-balance"] });
      setReversedStatus(`Entry ${variables.entryId} was reversed by ${reversal.id}.`);
      setReversing(null);
      setReason("");
      reverse.reset();
    },
  });

  function selectAccount(account: Account): void {
    setSelectedAccount((current) => (current?.id === account.id ? null : account));
    setEntryCursorStack([undefined]);
  }

  function clearSelection(): void {
    setSelectedAccount(null);
    setEntryCursorStack([undefined]);
  }

  function openReverse(entry: JournalEntry): void {
    setReversing(entry);
    setReason("");
    setReversedStatus(null);
    reverse.reset();
  }

  const columns = useMemo<ColumnDef<Account>[]>(
    () => [
      {
        header: "Account",
        accessorKey: "name",
        cell: ({ row }) => (
          <button
            type="button"
            aria-pressed={selectedAccount?.id === row.original.id}
            onClick={() => selectAccount(row.original)}
            className="rounded-md font-medium text-sky-700 outline-none hover:underline focus-visible:ring-2 focus-visible:ring-sky-500 dark:text-sky-400"
          >
            {row.original.name}
          </button>
        ),
      },
      { header: "Type", accessorKey: "type" },
      { header: "Normal side", accessorKey: "normal_side" },
      { header: "Currency", accessorKey: "currency" },
      {
        header: "Overdraft limit",
        id: "overdraft",
        cell: ({ row }) => (
          <span className="tabular-nums">
            {formatMinorUnits(row.original.overdraft_limit_minor, row.original.currency)}
          </span>
        ),
      },
      {
        header: "Created",
        id: "created",
        cell: ({ row }) => (
          <Timestamp value={row.original.created_at} className="text-xs text-slate-500 dark:text-slate-400" />
        ),
      },
    ],
    [selectedAccount],
  );

  // TanStack Table's useReactTable returns functions the React Compiler lint rule cannot verify
  // for memoization. The table state is local to this component and read in the same render pass.
  // eslint-disable-next-line react-hooks/incompatible-library
  const table = useReactTable({
    data: accountRows,
    columns,
    getCoreRowModel: getCoreRowModel(),
  });

  const nextAccountCursor = accounts.data?.next_cursor ?? null;
  const nextEntryCursor = entries.data?.next_cursor ?? null;
  const imbalances = trial.data?.rows.filter((row) => row.net_minor !== 0) ?? [];
  const balanced = trial.data !== undefined && trial.data.balanced && imbalances.length === 0;

  return (
    <section aria-labelledby="ledger-title" className="space-y-8">
      <div>
        <h1 id="ledger-title" className="text-xl font-semibold tracking-tight">
          Ledger explorer
        </h1>
        <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
          The merchant's accounts, journal entries with their postings, and the trial balance. The
          journal is append-only: an entry is corrected by reversing it, never by editing it.
        </p>
      </div>

      {linkedEntryId !== undefined && (
        <section aria-labelledby="linked-entry-title" className="space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h2 id="linked-entry-title" className="text-lg font-semibold tracking-tight">
              Linked entry
            </h2>
            <Link to="/ledger" search={{}} className="text-sm text-sky-700 hover:underline dark:text-sky-400">
              Clear
            </Link>
          </div>
          {linkedEntry.isPending ? (
            <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
              Loading entry…
            </p>
          ) : linkedEntry.isError ? (
            <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
              {linkedEntry.error instanceof Error ? linkedEntry.error.message : "The entry could not be loaded."}
            </p>
          ) : (
            <div className="rounded-lg border border-slate-200 bg-white p-3 dark:border-slate-800 dark:bg-slate-900">
              <div className="flex flex-wrap items-center gap-2">
                <span className="inline-flex rounded-full bg-slate-100 px-2 py-0.5 text-xs font-medium text-slate-700 dark:bg-slate-800 dark:text-slate-300">
                  {linkedEntry.data.type}
                </span>
                <code className="font-mono text-xs">{linkedEntry.data.id}</code>
                {linkedEntry.data.description !== undefined && <p className="text-sm">{linkedEntry.data.description}</p>}
                <Timestamp value={linkedEntry.data.effective_at} className="ml-auto text-xs text-slate-500 dark:text-slate-400" />
              </div>
              <div className="mt-2">
                <PostingsTable postings={linkedEntry.data.postings} accounts={accountsById} />
              </div>
            </div>
          )}
        </section>
      )}

      <section aria-labelledby="accounts-title" className="space-y-3">
        <h2 id="accounts-title" className="text-lg font-semibold tracking-tight">
          Accounts
        </h2>
        {accounts.isError && (
          <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {accounts.error instanceof Error ? accounts.error.message : "The accounts could not be loaded."}
          </p>
        )}

        <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
          <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
            <thead className="bg-slate-50 dark:bg-slate-800/50">
              {table.getHeaderGroups().map((headerGroup) => (
                <tr key={headerGroup.id}>
                  {headerGroup.headers.map((header) => (
                    <th
                      key={header.id}
                      scope="col"
                      className={`${CELL} text-left font-medium text-slate-600 dark:text-slate-300`}
                    >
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
                    {accounts.isPending ? "Loading accounts…" : "No accounts to show."}
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-3">
          <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
            {accounts.isPending
              ? "Loading…"
              : `${table.getRowModel().rows.length} on this page${accounts.isFetching ? " · refreshing" : ""}`}
          </p>
          <div className="flex items-center gap-2">
            <button
              type="button"
              className={BUTTON}
              disabled={accountCursorStack.length === 1 || accounts.isFetching}
              onClick={() => setAccountCursorStack((stack) => stack.slice(0, -1))}
            >
              Previous
            </button>
            <span className="text-sm">Page {accountCursorStack.length}</span>
            <button
              type="button"
              className={BUTTON}
              disabled={nextAccountCursor === null || accounts.isFetching}
              onClick={() => {
                if (nextAccountCursor !== null) {
                  setAccountCursorStack((stack) => [...stack, nextAccountCursor]);
                }
              }}
            >
              Next
            </button>
          </div>
        </div>

        {selectedAccount !== null && (
          <div className="rounded-lg border border-slate-200 bg-slate-50 p-4 dark:border-slate-800 dark:bg-slate-900/50">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h3 className="text-sm font-semibold">
                {selectedAccount.name} · {selectedAccount.currency} · {selectedAccount.normal_side}-normal ·{" "}
                {selectedAccount.type}
              </h3>
              <button type="button" className={SMALL_BUTTON} onClick={clearSelection}>
                Clear selection
              </button>
            </div>
            <div className="mt-3">
              <AsOfPicker value={balancesAsOf} onChange={setBalancesAsOf} />
            </div>
            <div className="mt-3">
              {selectedBalances.isPending ? (
                <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
                  Loading account balances…
                </p>
              ) : selectedBalances.isError ? (
                <p role="alert" className="text-sm text-red-700 dark:text-red-300">
                  {selectedBalances.error instanceof Error
                    ? selectedBalances.error.message
                    : "The account balances could not be loaded."}
                </p>
              ) : (
                <>
                  <BalanceSummary
                    currency={selectedBalances.data.currency}
                    pendingMinor={selectedBalances.data.pending_minor}
                    postedMinor={selectedBalances.data.posted_minor}
                    availableMinor={selectedBalances.data.available_minor}
                  />
                  <p className="mt-2 text-xs text-slate-500 dark:text-slate-400">
                    As of <Timestamp value={selectedBalances.data.as_of} /> · version{" "}
                    {selectedBalances.data.version}
                  </p>
                </>
              )}
            </div>
          </div>
        )}
      </section>

      <section aria-labelledby="entries-title" className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h2 id="entries-title" className="text-lg font-semibold tracking-tight">
            Journal entries
          </h2>
          {selectedAccount !== null && (
            <p className="text-sm text-slate-600 dark:text-slate-400">
              Filtered by account {selectedAccount.name}{" "}
              <button type="button" onClick={clearSelection} className="text-sky-700 underline outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:text-sky-400">
                clear
              </button>
            </p>
          )}
        </div>

        {reversedStatus !== null && (
          <p role="status" className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200">
            {reversedStatus}
          </p>
        )}

        {entries.isPending ? (
          <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
            Loading journal entries…
          </p>
        ) : entries.isError ? (
          <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {entries.error instanceof Error ? entries.error.message : "The journal entries could not be loaded."}
          </p>
        ) : (
          <ul aria-label="Journal entries" className="space-y-3">
            {(entries.data?.data ?? []).map((entry) => (
              <JournalEntryCard key={entry.id} entry={entry} accounts={accountsById} onReverse={openReverse} />
            ))}
            {(entries.data?.data ?? []).length === 0 && (
              <li className="rounded-md border border-dashed border-slate-300 px-3 py-6 text-center text-sm text-slate-500 dark:text-slate-400 dark:border-slate-700 ">
                No journal entries to show.
              </li>
            )}
          </ul>
        )}

        <div className="flex flex-wrap items-center justify-between gap-3">
          <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
            {entries.isPending
              ? "Loading…"
              : `${entries.data?.data.length ?? 0} on this page${entries.isFetching ? " · refreshing" : ""}`}
          </p>
          <div className="flex items-center gap-2">
            <button
              type="button"
              className={BUTTON}
              disabled={entryCursorStack.length === 1 || entries.isFetching}
              onClick={() => setEntryCursorStack((stack) => stack.slice(0, -1))}
            >
              Previous
            </button>
            <span className="text-sm">Page {entryCursorStack.length}</span>
            <button
              type="button"
              className={BUTTON}
              disabled={nextEntryCursor === null || entries.isFetching}
              onClick={() => {
                if (nextEntryCursor !== null) {
                  setEntryCursorStack((stack) => [...stack, nextEntryCursor]);
                }
              }}
            >
              Next
            </button>
          </div>
        </div>
      </section>

      <section aria-labelledby="trial-title" className="space-y-3">
        <h2 id="trial-title" className="text-lg font-semibold tracking-tight">
          Trial balance
        </h2>
        {trial.isPending ? (
          <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
            Loading trial balance…
          </p>
        ) : trial.isError ? (
          <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {trial.error instanceof Error ? trial.error.message : "The trial balance could not be loaded."}
          </p>
        ) : (
          <>
            {balanced ? (
              <p
                role="status"
                className="rounded-md bg-emerald-50 px-3 py-2 text-sm font-medium text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200"
              >
                All layers balance
              </p>
            ) : (
              <p
                role="alert"
                className="rounded-md bg-red-50 px-3 py-2 text-sm font-medium text-red-700 dark:bg-red-950 dark:text-red-300"
              >
                Out of balance:{" "}
                {imbalances.length > 0
                  ? imbalances.map((row) => `${row.currency} ${row.layer} net ${row.net_minor}`).join(", ")
                  : "the API reports balanced=false without a non-zero row"}
                .
              </p>
            )}
            <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
              <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
                <caption className="sr-only">
                  Trial balance rows: debits, credits and net per currency and layer, as of{" "}
                  {trial.data.as_of}
                </caption>
                <thead className="bg-slate-50 dark:bg-slate-800/50">
                  <tr>
                    {["Currency", "Layer", "Debits", "Credits", "Net"].map((heading, index) => (
                      <th
                        key={heading}
                        scope="col"
                        className={`${CELL} font-medium text-slate-600 dark:text-slate-300 ${index > 1 ? "text-right" : "text-left"}`}
                      >
                        {heading}
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
                  {trial.data.rows.map((row) => (
                    <tr key={`${row.currency}-${row.layer}`}>
                      <th scope="row" className={`${CELL} text-left font-medium`}>
                        {row.currency}
                      </th>
                      <td className={CELL}>{row.layer}</td>
                      <td className={`${CELL} text-right tabular-nums`}>
                        {formatMinorUnits(row.debits_minor, row.currency)}
                      </td>
                      <td className={`${CELL} text-right tabular-nums`}>
                        {formatMinorUnits(row.credits_minor, row.currency)}
                      </td>
                      <td className={`${CELL} text-right tabular-nums`}>
                        {formatMinorUnits(row.net_minor, row.currency)}
                      </td>
                    </tr>
                  ))}
                  {trial.data.rows.length === 0 && (
                    <tr>
                      <td colSpan={5} className={`${CELL} text-center text-slate-500 dark:text-slate-400`}>
                        No trial balance rows to show.
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
            <p className="text-xs text-slate-500 dark:text-slate-400">
              As of <Timestamp value={trial.data.as_of} />
            </p>
          </>
        )}
      </section>

      <Dialog
        open={reversing !== null}
        title="Reverse journal entry"
        onClose={() => {
          setReversing(null);
          setReason("");
          reverse.reset();
        }}
      >
        {reversing !== null && (
          <form
            onSubmit={(event) => {
              event.preventDefault();
              if (reason.trim() !== "") {
                reverse.mutate({ entryId: reversing.id, reason: reason.trim() });
              }
            }}
          >
            <p className="text-sm text-slate-600 dark:text-slate-400">
              Posts a new entry with the negated postings of <code className="font-mono">{reversing.id}</code>.
              The original is never modified, and an entry can be reversed at most once.
            </p>
            <label htmlFor={reasonId} className="mt-4 block text-sm font-medium">
              Reason
            </label>
            <input
              id={reasonId}
              required
              value={reason}
              onChange={(event) => setReason(event.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
            />
            {reverse.isError && (
              <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
                {reverse.error instanceof Error ? reverse.error.message : "The reversal failed."}
              </p>
            )}
            <div className="mt-5 flex justify-end gap-2">
              <button
                type="button"
                className={BUTTON}
                onClick={() => {
                  setReversing(null);
                  setReason("");
                  reverse.reset();
                }}
              >
                Cancel
              </button>
              <button
                type="submit"
                className="rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white"
                disabled={reason.trim() === "" || reverse.isPending}
              >
                {reverse.isPending ? "Reversing…" : "Reverse entry"}
              </button>
            </div>
          </form>
        )}
      </Dialog>
    </section>
  );
}

function JournalEntryCard({
  entry,
  accounts,
  onReverse,
}: {
  entry: JournalEntry;
  accounts: AccountIndex;
  onReverse: (entry: JournalEntry) => void;
}) {
  const [open, setOpen] = useState(false);
  const panelId = useId();
  return (
    <li className="rounded-lg border border-slate-200 bg-white p-3 dark:border-slate-800 dark:bg-slate-900">
      <div className="flex flex-wrap items-center gap-2">
        <span className="inline-flex rounded-full bg-slate-100 px-2 py-0.5 text-xs font-medium text-slate-700 dark:bg-slate-800 dark:text-slate-300">
          {entry.type}
        </span>
        <code className="font-mono text-xs">{entry.id}</code>
        {entry.description !== undefined && <p className="text-sm">{entry.description}</p>}
        {entry.reverses_entry_id !== undefined && (
          <span className="text-xs text-slate-500 dark:text-slate-400">reverses {entry.reverses_entry_id}</span>
        )}
        <Timestamp
          value={entry.effective_at}
          className="ml-auto text-xs text-slate-500 dark:text-slate-400"
        />
      </div>
      <div className="mt-2 flex flex-wrap gap-2">
        <button type="button" aria-expanded={open} aria-controls={panelId} onClick={() => setOpen((current) => !current)} className={SMALL_BUTTON}>
          {open ? "Hide" : "Show"} postings
        </button>
        <button type="button" onClick={() => onReverse(entry)} className={SMALL_BUTTON}>
          Reverse
        </button>
      </div>
      {open && (
        <div id={panelId} className="mt-2">
          <PostingsTable postings={entry.postings} accounts={accounts} />
        </div>
      )}
    </li>
  );
}
