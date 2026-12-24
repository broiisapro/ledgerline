import { useMutation, useQuery } from "@tanstack/react-query";
import { useState, type ReactNode } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { useApiNow, utcDate } from "../../api/clock";
import { problemDetail } from "../../api/errors";
import type { components } from "../../api/schema";

type RiskBacktestResult = components["schemas"]["RiskBacktestResult"];

/** What a run was asked, kept in the form the person sees so it can be compared with the form. */
interface BacktestInput {
  rulesYaml: string;
  /** First UTC day, included. */
  from: string;
  /** Last UTC day, included. */
  to: string;
}

/** The contract's `maxLength` for `rules_yaml`. */
const MAX_RULES_LENGTH = 65_536;
const DAY_MS = 24 * 60 * 60 * 1000;
const DEFAULT_RANGE_DAYS = 30;

const CELL = "px-3 py-2 text-sm";
const INPUT =
  "mt-1 block w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";
const CARD = "rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900";
const ERROR = "rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300";
const FIELD_ERROR = "mt-1 text-sm text-red-700 dark:text-red-300";
const TERM = "text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400";

const COUNT_FORMAT = new Intl.NumberFormat("en-CA");
const SHARE_FORMAT = new Intl.NumberFormat("en-CA", {
  style: "percent",
  minimumFractionDigits: 1,
  maximumFractionDigits: 1,
});

/** One decimal, but a share that is not quite 0 or 100 % is never rounded to it. */
function formatShare(share: number): string {
  if (share > 0 && share < 0.001) {
    return "<0.1%";
  }
  if (share < 1 && share > 0.999) {
    return ">99.9%";
  }
  return SHARE_FORMAT.format(share);
}

function rulesProblem(rulesYaml: string): string | null {
  if (rulesYaml.trim() === "") {
    return "Enter a rules file.";
  }
  // The contract counts characters. `length` counts some of them twice and never too few, so the
  // exact count is only needed when `length` is over the limit.
  if (rulesYaml.length > MAX_RULES_LENGTH) {
    const characters = Array.from(rulesYaml).length;
    if (characters > MAX_RULES_LENGTH) {
      return `The rules file has ${COUNT_FORMAT.format(characters)} characters. The limit is ${COUNT_FORMAT.format(MAX_RULES_LENGTH)}.`;
    }
  }
  return null;
}

function rangeProblem(from: string, to: string): string | null {
  const isDay = (value: string) => /^\d{4}-\d{2}-\d{2}$/.test(value);
  if (!isDay(from) || !isDay(to)) {
    return "Choose both a first and a last day.";
  }
  if (from > to) {
    return "The first day must not be after the last day.";
  }
  return null;
}

/** The start of a UTC day, or of a later one, as the API's instant. */
function startOfUtcDay(day: string, daysLater = 0): string {
  const instant = new Date(Date.parse(`${day}T00:00:00Z`) + daysLater * DAY_MS);
  return instant.toISOString().replace(".000Z", "Z");
}

/**
 * Tries edited risk rules on past payments: `GET /v1/risk/rules` fills the text, and
 * `POST /v1/risk/backtest` judges it. The page never reads the YAML itself.
 */
export function RiskBacktestPage() {
  const clock = useApiNow();
  // `null` means "not touched": the field then follows the active rules or the API's clock. Any
  // edit, even to an empty text, is kept, so a later answer cannot overwrite it.
  const [rulesDraft, setRulesDraft] = useState<string | null>(null);
  const [fromChoice, setFromChoice] = useState<string | null>(null);
  const [toChoice, setToChoice] = useState<string | null>(null);

  const activeRules = useQuery({
    queryKey: ["risk-rules"],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/risk/rules");
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/risk/rules failed with ${response.status}`));
      }
      return data;
    },
  });

  // The result is read from the mutation and never copied into state: the hook only follows its
  // latest run, so an older answer cannot replace a newer one.
  const backtest = useMutation({
    mutationFn: async (input: BacktestInput) => {
      const { data, error, response } = await api.POST("/v1/risk/backtest", {
        params: { header: { "Idempotency-Key": newIdempotencyKey() } },
        body: {
          rules_yaml: input.rulesYaml,
          from: startOfUtcDay(input.from),
          // The API leaves `to` out of the range, so the last day ends where the next one starts.
          to: startOfUtcDay(input.to, 1),
        },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /v1/risk/backtest failed with ${response.status}`));
      }
      return data;
    },
  });

  const rulesYaml = rulesDraft ?? activeRules.data?.rules_yaml ?? "";
  // Both days count, so the first day of a 30-day range is 29 days before the last.
  const from =
    fromChoice ??
    (clock.now === null ? "" : utcDate(new Date(clock.now.getTime() - (DEFAULT_RANGE_DAYS - 1) * DAY_MS)));
  const to = toChoice ?? (clock.now === null ? "" : utcDate(clock.now));

  const rulesError = rulesProblem(rulesYaml);
  const rangeError = rangeProblem(from, to);
  // An empty field is only a mistake once the person has touched it, not while its default loads.
  const shownRulesError = rulesDraft === null && rulesYaml === "" ? null : rulesError;
  const shownRangeError =
    (fromChoice === null && from === "") || (toChoice === null && to === "") ? null : rangeError;
  const canRun = rulesError === null && rangeError === null && !backtest.isPending;

  const ranInput = backtest.variables;
  const outdated =
    ranInput !== undefined && (ranInput.rulesYaml !== rulesYaml || ranInput.from !== from || ranInput.to !== to);

  return (
    <section aria-labelledby="risk-backtest-title" className="space-y-6">
      <div>
        <h1 id="risk-backtest-title" className="text-xl font-semibold tracking-tight">
          Risk backtest
        </h1>
        <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
          Edit the risk rules and see what they would have decided on past payments. A backtest
          changes nothing: the active rules and the payments stay as they are.
        </p>
      </div>

      <form
        noValidate
        className={`${CARD} space-y-4`}
        onSubmit={(event) => {
          event.preventDefault();
          if (canRun) {
            backtest.mutate({ rulesYaml, from, to });
          }
        }}
      >
        <div>
          {activeRules.isError && (
            <div role="alert" className={`${ERROR} mb-3`}>
              <p className="whitespace-pre-wrap break-words">{activeRules.error.message}</p>
              <p className="mt-1">
                The active rules could not be loaded. You can still paste a rules file and run it.
              </p>
            </div>
          )}
          <div className="flex flex-wrap items-end justify-between gap-2">
            <label htmlFor="risk-rules" className="block text-sm font-medium">
              Rules (YAML)
            </label>
            <button
              type="button"
              className={BUTTON}
              disabled={activeRules.data === undefined}
              onClick={() => setRulesDraft(null)}
            >
              Reset to the active rules
            </button>
          </div>
          <textarea
            id="risk-rules"
            rows={16}
            wrap="off"
            spellCheck={false}
            autoCapitalize="off"
            autoComplete="off"
            value={rulesYaml}
            onChange={(event) => setRulesDraft(event.target.value)}
            aria-invalid={shownRulesError !== null}
            aria-describedby={shownRulesError === null ? undefined : "risk-rules-error"}
            className={`${INPUT} font-mono`}
          />
          {shownRulesError !== null && (
            <p id="risk-rules-error" role="alert" className={FIELD_ERROR}>
              {shownRulesError}
            </p>
          )}
          {activeRules.isPending ? (
            <p role="status" className="mt-1 text-sm text-slate-500 dark:text-slate-400">
              Loading the active rules…
            </p>
          ) : (
            activeRules.data !== undefined && (
              <p role="status" className="mt-1 text-sm text-slate-600 dark:text-slate-400">
                Active rules: version {activeRules.data.version}
                {rulesYaml !== activeRules.data.rules_yaml && " · the text above differs from them"}
              </p>
            )
          )}
        </div>

        <fieldset aria-describedby={shownRangeError === null ? "risk-range-hint" : "risk-range-hint risk-range-error"}>
          <legend className="text-sm font-medium">Payments to judge again</legend>
          <div className="mt-2 flex flex-wrap gap-3">
            <div>
              <label htmlFor="risk-from" className="block text-sm font-medium">
                From
              </label>
              <input
                id="risk-from"
                type="date"
                value={from}
                onChange={(event) => setFromChoice(event.target.value)}
                aria-invalid={shownRangeError !== null}
                className={INPUT}
              />
            </div>
            <div>
              <label htmlFor="risk-to" className="block text-sm font-medium">
                To
              </label>
              <input
                id="risk-to"
                type="date"
                value={to}
                onChange={(event) => setToChoice(event.target.value)}
                aria-invalid={shownRangeError !== null}
                className={INPUT}
              />
            </div>
          </div>
          <p id="risk-range-hint" className="mt-1 text-xs text-slate-500 dark:text-slate-400">
            Whole days in UTC. Both days are included.
          </p>
          {shownRangeError !== null && (
            <p id="risk-range-error" role="alert" className={FIELD_ERROR}>
              {shownRangeError}
            </p>
          )}
        </fieldset>

        <button type="submit" className={PRIMARY_BUTTON} disabled={!canRun}>
          {backtest.isPending ? "Running…" : "Run backtest"}
        </button>
      </form>

      {backtest.isPending && (
        <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
          Running the backtest…
        </p>
      )}
      {backtest.isError && (
        <p role="alert" className={`${ERROR} whitespace-pre-wrap break-words`}>
          {backtest.error.message}
        </p>
      )}
      {backtest.isSuccess && (
        <BacktestResult result={backtest.data} input={backtest.variables} outdated={outdated} />
      )}
    </section>
  );
}

function BacktestResult({
  result,
  input,
  outdated,
}: {
  result: RiskBacktestResult;
  input: BacktestInput;
  outdated: boolean;
}) {
  const { evaluated, changed, by_action: byAction } = result;
  const stopped = byAction.REVIEW + byAction.BLOCK;

  return (
    <section aria-labelledby="risk-result-title" className="space-y-4">
      <div>
        <h2 id="risk-result-title" className="text-lg font-semibold tracking-tight">
          Result
        </h2>
        <p className="mt-1 text-sm text-slate-600 dark:text-slate-400">
          Payments from {input.from} to {input.to} (UTC).
        </p>
      </div>

      {outdated && (
        <p role="status" className="rounded-md bg-amber-50 px-3 py-2 text-sm text-amber-900 dark:bg-amber-950 dark:text-amber-200">
          This result belongs to an earlier input. The rules or the dates have changed since that
          run; run the backtest again to update it.
        </p>
      )}

      {evaluated === 0 ? (
        <p role="status" className="rounded-md border border-dashed border-slate-300 px-3 py-6 text-center text-sm text-slate-500 dark:border-slate-700 dark:text-slate-400">
          No payments were evaluated in this range, so there is nothing to compare. Try other dates.
        </p>
      ) : (
        <>
          <p role="status" className="text-sm">
            The backtest is done. These rules decide {COUNT_FORMAT.format(changed)} of{" "}
            {COUNT_FORMAT.format(evaluated)} payments differently.
          </p>

          <dl className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <Figure term="Payments evaluated" value={COUNT_FORMAT.format(evaluated)} />
            <Figure
              term="Decided differently"
              value={`${COUNT_FORMAT.format(changed)} (${formatShare(changed / evaluated)})`}
            />
            <Figure term="Precision" value={result.precision === null ? "Not available" : formatShare(result.precision)}>
              {result.precision === null && (
                <p className="mt-1 text-sm">
                  {stopped === 0
                    ? "These rules hold or block no payment in this range."
                    : "None of the payments these rules hold or block has a label."}
                </p>
              )}
              <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">
                Of the payments these rules hold or block, the share that the labels of simulated
                traffic mark as fraud.
              </p>
            </Figure>
            <Figure term="Recall" value={result.recall === null ? "Not available" : formatShare(result.recall)}>
              {result.recall === null && (
                <p className="mt-1 text-sm">No payment in this range is labelled as fraud.</p>
              )}
              <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">
                Of the payments that the labels of simulated traffic mark as fraud, the share these
                rules hold or block.
              </p>
            </Figure>
          </dl>

          <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
            <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
              <caption className="sr-only">Decisions of these rules</caption>
              <thead className="bg-slate-50 dark:bg-slate-800/50">
                <tr>
                  {["Decision", "Payments", "Share"].map((heading) => (
                    <th key={heading} scope="col" className={`${CELL} text-left font-medium text-slate-600 dark:text-slate-300`}>
                      {heading}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
                {(
                  [
                    ["Allow", byAction.ALLOW],
                    ["Hold for review", byAction.REVIEW],
                    ["Block", byAction.BLOCK],
                  ] as const
                ).map(([label, count]) => (
                  <tr key={label}>
                    <th scope="row" className={`${CELL} text-left font-normal`}>
                      {label}
                    </th>
                    <td className={`${CELL} tabular-nums`}>{COUNT_FORMAT.format(count)}</td>
                    <td className={`${CELL} tabular-nums`}>{formatShare(count / evaluated)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
    </section>
  );
}

function Figure({ term, value, children }: { term: string; value: string; children?: ReactNode }) {
  return (
    <div className={CARD}>
      <dt className={TERM}>{term}</dt>
      <dd className="mt-0.5">
        <p className="text-lg font-semibold tabular-nums">{value}</p>
        {children}
      </dd>
    </div>
  );
}
