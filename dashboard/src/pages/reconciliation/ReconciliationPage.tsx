import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useState } from "react";

import { api } from "../../api/client";
import { ReconciliationBreakTypeValues } from "../../api/enums.generated";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { Timestamp } from "../../components/Timestamp";

type ReconciliationBreakType = components["schemas"]["ReconciliationBreakType"];
type ReconciliationRun = components["schemas"]["ReconciliationRun"];
type ReconciliationRunStatus = components["schemas"]["ReconciliationRunStatus"];

const PAGE_SIZE = 10;
const CELL = "px-3 py-2 text-sm";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const SMALL_BUTTON =
  "rounded-md border border-slate-300 px-2 py-1 text-xs font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";

const RUN_STATUS_STYLES: Record<ReconciliationRunStatus, string> = {
  running: "bg-sky-100 text-sky-900 dark:bg-sky-950 dark:text-sky-200",
  completed: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  failed: "bg-red-100 text-red-900 dark:bg-red-950 dark:text-red-200",
};

const TYPE_STYLES: Record<ReconciliationBreakType, string> = {
  MISSING_IN_LEDGER: "bg-rose-100 text-rose-900 dark:bg-rose-950 dark:text-rose-200",
  MISSING_IN_SETTLEMENT: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  DUPLICATE: "bg-violet-100 text-violet-900 dark:bg-violet-950 dark:text-violet-200",
  AMOUNT_MISMATCH: "bg-sky-100 text-sky-900 dark:bg-sky-950 dark:text-sky-200",
};

const BREAK_COUNT_KEYS = [
  { key: "missing_in_ledger", label: "missing in ledger" },
  { key: "missing_in_settlement", label: "missing in settlement" },
  { key: "duplicate", label: "duplicate" },
  { key: "amount_mismatch", label: "amount mismatch" },
] as const;

/**
 * FR-1.29's reconciliation page: runs with their matched counts and break counts by type, the
 * selected run's breaks filterable by type and showing both the settlement and the ledger side,
 * links to the ledger entries involved, and the CSV export.
 */
export function ReconciliationPage() {
  const [runCursorStack, setRunCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [selectedRunId, setSelectedRunId] = useState<string | null>(null);
  const [breakType, setBreakType] = useState<ReconciliationBreakType | "">("");
  const [breakCursorStack, setBreakCursorStack] = useState<(string | undefined)[]>([undefined]);

  const runCursor = runCursorStack.at(-1);
  const breakCursor = breakCursorStack.at(-1);

  const runs = useQuery({
    queryKey: ["reconciliation-runs", { cursor: runCursor }],
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/reconciliation/runs", {
        params: { query: { limit: PAGE_SIZE, cursor: runCursor } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/reconciliation/runs failed with ${response.status}`));
      }
      return data;
    },
  });
  const runRows = runs.data?.data ?? [];
  const selectedRun = runRows.find((run) => run.id === selectedRunId) ?? null;

  const breaks = useQuery({
    queryKey: ["reconciliation-breaks", selectedRunId, breakType, { cursor: breakCursor }],
    enabled: selectedRunId !== null,
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const runId = selectedRunId ?? "";
      const { data, error, response } = await api.GET("/v1/reconciliation/runs/{id}/breaks", {
        params: {
          path: { id: runId },
          query: {
            limit: PAGE_SIZE,
            cursor: breakCursor,
            type: breakType === "" ? undefined : breakType,
          },
        },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/reconciliation/runs/${runId}/breaks failed with ${response.status}`));
      }
      return data;
    },
  });
  const breakRows = breaks.data?.data ?? [];

  return (
    <section aria-labelledby="reconciliation-title" className="space-y-6">
      <div>
        <h1 id="reconciliation-title" className="text-xl font-semibold tracking-tight">
          Reconciliation
        </h1>
        <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
          Each run matches a settlement file against the ledger by processor reference and
          idempotency key. A matching record posts the settlement entry and moves funds from
          pending to available; everything else is a break.
        </p>
      </div>

      <section aria-labelledby="runs-title" className="space-y-3">
        <h2 id="runs-title" className="text-lg font-semibold tracking-tight">
          Runs
        </h2>

        {runs.isError && (
          <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {runs.error instanceof Error ? runs.error.message : "The runs could not be loaded."}
          </p>
        )}

        {runs.isPending ? (
          <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
            Loading runs…
          </p>
        ) : (
          <ul aria-label="Reconciliation runs" className="space-y-3">
            {runRows.map((run) => (
              <RunCard
                key={run.id}
                run={run}
                selected={selectedRunId === run.id}
                onSelect={() => {
                  setSelectedRunId((current) => (current === run.id ? null : run.id));
                  setBreakType("");
                  setBreakCursorStack([undefined]);
                }}
              />
            ))}
            {runRows.length === 0 && (
              <li className="rounded-md border border-dashed border-slate-300 px-3 py-6 text-center text-sm text-slate-500 dark:text-slate-400 dark:border-slate-700 ">
                No reconciliation runs yet.
              </li>
            )}
          </ul>
        )}

        <div className="flex flex-wrap items-center justify-between gap-3">
          <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
            {runs.isPending ? "Loading…" : `${runRows.length} on this page`}
          </p>
          <div className="flex items-center gap-2">
            <button
              type="button"
              className={BUTTON}
              disabled={runCursorStack.length === 1 || runs.isFetching}
              onClick={() => setRunCursorStack((stack) => stack.slice(0, -1))}
            >
              Previous
            </button>
            <span className="text-sm">Page {runCursorStack.length}</span>
            <button
              type="button"
              className={BUTTON}
              disabled={(runs.data?.next_cursor ?? null) === null || runs.isFetching}
              onClick={() => {
                const next = runs.data?.next_cursor;
                if (next !== null && next !== undefined) {
                  setRunCursorStack((stack) => [...stack, next]);
                }
              }}
            >
              Next
            </button>
          </div>
        </div>
      </section>

      {selectedRun !== null && (
        <section aria-labelledby="breaks-title" className="space-y-3">
          <div className="flex flex-wrap items-end justify-between gap-3">
            <h2 id="breaks-title" className="text-lg font-semibold tracking-tight">
              Breaks · {selectedRun.settlement_date}
            </h2>
            <div className="flex flex-wrap items-end gap-3">
              <div>
                <label htmlFor="break-type-filter" className="text-sm font-medium">
                  Type
                </label>
                <select
                  id="break-type-filter"
                  value={breakType}
                  onChange={(event) => {
                    setBreakType(event.target.value as ReconciliationBreakType | "");
                    setBreakCursorStack([undefined]);
                  }}
                  className="ml-2 rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
                >
                  <option value="">All</option>
                  {ReconciliationBreakTypeValues.map((value) => (
                    <option key={value} value={value}>
                      {value}
                    </option>
                  ))}
                </select>
              </div>
              <a
                href={`/v1/reconciliation/runs/${selectedRun.id}/breaks.csv`}
                download={`breaks-${selectedRun.id}.csv`}
                className={`${BUTTON} inline-flex`}
              >
                Download CSV
              </a>
            </div>
          </div>

          {breaks.isPending ? (
            <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
              Loading breaks…
            </p>
          ) : breaks.isError ? (
            <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
              {breaks.error instanceof Error ? breaks.error.message : "The breaks could not be loaded."}
            </p>
          ) : (
            <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
              <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
                <caption className="sr-only">Breaks of run {selectedRun.id}, settlement side and ledger side</caption>
                <thead className="bg-slate-50 dark:bg-slate-800/50">
                  <tr>
                    {["Type", "Record", "Processor ref", "Settlement gross", "Ledger gross", "Detail", "Ledger entry"].map(
                      (heading) => (
                        <th key={heading} scope="col" className={`${CELL} text-left font-medium text-slate-600 dark:text-slate-300`}>
                          {heading}
                        </th>
                      ),
                    )}
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
                  {breakRows.map((entry) => (
                    <tr key={entry.id}>
                      <td className={CELL}>
                        <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${TYPE_STYLES[entry.type]}`}>
                          {entry.type}
                        </span>
                      </td>
                      <td className={CELL}>{entry.record_type ?? "—"}</td>
                      <td className={`${CELL} break-all font-mono text-xs`}>{entry.processor_ref ?? "—"}</td>
                      <td className={`${CELL} tabular-nums`}>
                        {entry.settlement_gross_minor !== undefined && entry.currency !== undefined
                          ? formatMinorUnits(entry.settlement_gross_minor, entry.currency)
                          : "—"}
                      </td>
                      <td className={`${CELL} tabular-nums`}>
                        {entry.ledger_gross_minor !== undefined && entry.currency !== undefined
                          ? formatMinorUnits(entry.ledger_gross_minor, entry.currency)
                          : "—"}
                      </td>
                      <td className={CELL}>{entry.detail}</td>
                      <td className={`${CELL} break-all font-mono text-xs`}>
                        {entry.entry_id !== undefined ? (
                          <a
                            href={`/ledger?entry=${encodeURIComponent(entry.entry_id)}`}
                            className="text-sky-700 hover:underline dark:text-sky-400"
                          >
                            {entry.entry_id}
                          </a>
                        ) : (
                          <span className="text-slate-500 dark:text-slate-400">—</span>
                        )}
                      </td>
                    </tr>
                  ))}
                  {breakRows.length === 0 && (
                    <tr>
                      <td colSpan={7} className={`${CELL} text-center text-slate-500 dark:text-slate-400`}>
                        No breaks match this filter. The books and the settlement file agree.
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
          )}

          <div className="flex flex-wrap items-center justify-between gap-3">
            <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
              {breaks.isPending ? "Loading…" : `${breakRows.length} on this page`}
            </p>
            <div className="flex items-center gap-2">
              <button
                type="button"
                className={BUTTON}
                disabled={breakCursorStack.length === 1 || breaks.isFetching}
                onClick={() => setBreakCursorStack((stack) => stack.slice(0, -1))}
              >
                Previous
              </button>
              <span className="text-sm">Page {breakCursorStack.length}</span>
              <button
                type="button"
                className={BUTTON}
                disabled={(breaks.data?.next_cursor ?? null) === null || breaks.isFetching}
                onClick={() => {
                  const next = breaks.data?.next_cursor;
                  if (next !== null && next !== undefined) {
                    setBreakCursorStack((stack) => [...stack, next]);
                  }
                }}
              >
                Next
              </button>
            </div>
          </div>
        </section>
      )}
    </section>
  );
}

function RunCard({
  run,
  selected,
  onSelect,
}: {
  run: ReconciliationRun;
  selected: boolean;
  onSelect: () => void;
}) {
  return (
    <li className="rounded-lg border border-slate-200 bg-white p-3 dark:border-slate-800 dark:bg-slate-900">
      <div className="flex flex-wrap items-center gap-2">
        <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${RUN_STATUS_STYLES[run.status]}`}>
          {run.status}
        </span>
        <span className="font-medium">{run.settlement_date}</span>
        <code className="font-mono text-xs text-slate-500 dark:text-slate-400">{run.id}</code>
        <Timestamp value={run.started_at} className="ml-auto text-xs text-slate-500 dark:text-slate-400" />
      </div>
      <p className="mt-2 text-xs text-slate-600 dark:text-slate-400">
        {run.matched_count} matched · {run.breaks_count} break(s)
      </p>
      <ul aria-label="Breaks by type" className="mt-2 flex flex-wrap gap-2">
        {BREAK_COUNT_KEYS.map(({ key, label }) => {
          const count = run.breaks_by_type[key];
          return (
            <li
              key={key}
              className={`rounded-full px-2 py-0.5 text-xs ${
                count > 0
                  ? "bg-rose-100 font-medium text-rose-900 dark:bg-rose-950 dark:text-rose-200"
                  : "bg-slate-100 text-slate-500 dark:text-slate-400 dark:bg-slate-800 "
              }`}
            >
              {label}: {count}
            </li>
          );
        })}
      </ul>
      <div className="mt-2">
        <button type="button" className={SMALL_BUTTON} aria-pressed={selected} onClick={onSelect}>
          {selected ? "Hide breaks" : "View breaks"}
        </button>
      </div>
    </li>
  );
}
