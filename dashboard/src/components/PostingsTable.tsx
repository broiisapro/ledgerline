import { formatMinorUnits, presentByNormalSide } from "../api/format";
import type { components } from "../api/schema";

type Account = components["schemas"]["Account"];
type Posting = components["schemas"]["Posting"];
type Layer = components["schemas"]["Layer"];

/** Accounts by id, so postings can show a name and a normal side instead of a raw id. */
export type AccountIndex = ReadonlyMap<string, Account>;

const LAYER_STYLES: Record<Layer, string> = {
  POSTED: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  PENDING: "bg-sky-100 text-sky-900 dark:bg-sky-950 dark:text-sky-200",
  ENCUMBERED: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
};

/**
 * A journal entry's postings. Wire amounts are storage-signed (debit positive); each amount is
 * presented by its account's normal side — the same presentation the API applies to balances — and
 * the raw wire value stays available in the cell's tooltip.
 */
export function PostingsTable({ postings, accounts }: { postings: Posting[]; accounts: AccountIndex }) {
  return (
    <table className="min-w-full text-xs">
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
        {postings.map((posting, index) => {
          const account = accounts.get(posting.account_id);
          const presented = presentByNormalSide(posting.amount_minor, account?.normal_side ?? "debit");
          return (
            <tr key={`${posting.account_id}-${index}`}>
              <td className="py-1 pr-3">
                {account !== undefined ? account.name : <code className="font-mono">{posting.account_id}</code>}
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
