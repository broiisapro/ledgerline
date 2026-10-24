import { useQuery } from "@tanstack/react-query";
import { useState } from "react";

import { api } from "../../api/client";
import { toLocalDateTimeInput } from "../../api/clock";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import { isDemoMode, useSession } from "../../auth/session";
import { AsOfPicker } from "../../components/AsOfPicker";
import { Timestamp } from "../../components/Timestamp";

const CELL = "px-3 py-2 text-sm";

/**
 * FR-1.29's balances page: pending, posted and available per currency from `GET /v1/balances`.
 * The as-of picker turns the chosen local instant into the RFC 3339 UTC `as_of` query parameter
 * and Clear returns to the current balances.
 *
 * In demo mode the picker's default is the API's simulated clock (decision K49), read from the
 * response's own `as_of`: the page's current-balances request is the clock read, so no second
 * request and no separate clock state is involved. The seed can be weeks ahead, and a default
 * taken from the browser would name a day that has not happened yet in the demo's world. Until the
 * user picks an instant the request stays "current"; the picker then sends that instant as `as_of`.
 */
export function BalancesPage() {
  const session = useSession();
  const demoMode = isDemoMode(session.data);
  const [asOfChoice, setAsOfChoice] = useState<string | null>(null);
  const asOfInstant = asOfChoice === null || asOfChoice === "" ? undefined : new Date(asOfChoice).toISOString();

  const balances = useQuery({
    queryKey: ["merchant-balances", asOfInstant ?? "current"],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/balances", {
        params: { query: { as_of: asOfInstant } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/balances failed with ${response.status}`));
      }
      return data;
    },
  });

  // The untouched picker shows the instant the page's own response names (the API clock in demo
  // mode); an explicit choice, including Clear, always wins.
  const defaultAsOf =
    demoMode && balances.data !== undefined ? toLocalDateTimeInput(new Date(balances.data.as_of), { seconds: true }) : "";
  const asOf = asOfChoice ?? defaultAsOf;

  return (
    <section aria-labelledby="balances-title" className="space-y-4">
      <div>
        <h1 id="balances-title" className="text-xl font-semibold tracking-tight">
          Balances
        </h1>
        <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
          Pending, posted and available per currency in normal-side presentation. Funds become
          available only after settlement, so available never includes pending funds.
        </p>
      </div>

      <AsOfPicker value={asOf} onChange={setAsOfChoice} />

      {balances.isPending ? (
        <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
          Loading balances…
        </p>
      ) : balances.isError ? (
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          {balances.error instanceof Error ? balances.error.message : "The balances could not be loaded."}
        </p>
      ) : (
        <>
          <p className="text-sm text-slate-600 dark:text-slate-400">
            As of <Timestamp value={balances.data.as_of} />
          </p>
          <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
            <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
              <caption className="sr-only">Merchant balances per currency</caption>
              <thead className="bg-slate-50 dark:bg-slate-800/50">
                <tr>
                  <th scope="col" className={`${CELL} text-left font-medium text-slate-600 dark:text-slate-300`}>
                    Currency
                  </th>
                  <th scope="col" className={`${CELL} text-right font-medium text-slate-600 dark:text-slate-300`}>
                    Pending
                  </th>
                  <th scope="col" className={`${CELL} text-right font-medium text-slate-600 dark:text-slate-300`}>
                    Posted
                  </th>
                  <th scope="col" className={`${CELL} text-right font-medium text-slate-600 dark:text-slate-300`}>
                    Available
                  </th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
                {balances.data.data.map((entry) => (
                  <tr key={entry.currency}>
                    <th scope="row" className={`${CELL} text-left font-medium`}>
                      {entry.currency}
                    </th>
                    <td className={`${CELL} text-right tabular-nums`}>
                      {formatMinorUnits(entry.pending_minor, entry.currency)}
                    </td>
                    <td className={`${CELL} text-right tabular-nums`}>
                      {formatMinorUnits(entry.posted_minor, entry.currency)}
                    </td>
                    <td className={`${CELL} text-right tabular-nums`}>
                      {formatMinorUnits(entry.available_minor, entry.currency)}
                    </td>
                  </tr>
                ))}
                {balances.data.data.length === 0 && (
                  <tr>
                    <td colSpan={4} className={`${CELL} text-center text-slate-500 dark:text-slate-400`}>
                      No balances to show.
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        </>
      )}
    </section>
  );
}
