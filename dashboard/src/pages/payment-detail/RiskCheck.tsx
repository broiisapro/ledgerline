import type { ReactNode } from "react";

import { CurrencyCodeValues } from "../../api/enums.generated";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { Timestamp } from "../../components/Timestamp";

type RiskAction = components["schemas"]["RiskAction"];
type RiskDecision = components["schemas"]["RiskDecision"];
type RiskReason = components["schemas"]["RiskReason"];

const LABEL = "text-xs uppercase tracking-wide text-slate-500 dark:text-slate-400";
const MUTED = "text-slate-500 dark:text-slate-400";
const BADGE = "inline-flex rounded-full px-2 py-0.5 text-xs font-medium";

const ACTION_STYLES: Record<RiskAction, string> = {
  ALLOW: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  REVIEW: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  BLOCK: "bg-red-100 text-red-900 dark:bg-red-950 dark:text-red-200",
};

/** Deeper values are printed as JSON: more indentation would leave no room for text on a phone. */
const MAX_NESTING = 3;

/** What the risk check decided and why. The rules that fired come first because they explain the score. */
export function RiskCheck({ risk, currency }: { risk: RiskDecision; currency: string }) {
  const fired = risk.reasons.filter((reason) => reason.fired);
  const notFired = risk.reasons.filter((reason) => !reason.fired);

  return (
    <section aria-labelledby="risk-check-title" className="space-y-3">
      <h2 id="risk-check-title" className="text-lg font-semibold tracking-tight">
        Risk check
      </h2>
      <div className="space-y-4 rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <dl className="grid gap-x-6 gap-y-3 text-sm sm:grid-cols-3">
          <div>
            <dt className={LABEL}>Decision</dt>
            <dd className="mt-0.5">
              <span className={`${BADGE} ${ACTION_STYLES[risk.action]}`}>{risk.action}</span>
            </dd>
          </div>
          <div>
            <dt className={LABEL}>Score</dt>
            <dd className="mt-0.5 tabular-nums">{risk.score}</dd>
          </div>
          <div>
            <dt className={LABEL}>Decided</dt>
            <dd className="mt-0.5">
              <Timestamp value={risk.decided_at} />
            </dd>
          </div>
        </dl>
        {risk.reasons.length === 0 && <p className={`text-sm ${MUTED}`}>No rules were recorded for this check.</p>}
        <RuleGroup title="Rules that fired" reasons={fired} currency={currency} />
        <RuleGroup title="Rules that did not fire" reasons={notFired} currency={currency} />
      </div>
    </section>
  );
}

function RuleGroup({ title, reasons, currency }: { title: string; reasons: RiskReason[]; currency: string }) {
  if (reasons.length === 0) {
    return null;
  }
  return (
    <div className="space-y-2">
      <h3 className="text-sm font-semibold">{title}</h3>
      <ul aria-label={title} className="space-y-2">
        {reasons.map((reason, index) => (
          <Rule key={`${reason.rule}-${index}`} reason={reason} currency={currency} />
        ))}
      </ul>
    </div>
  );
}

function Rule({ reason, currency }: { reason: RiskReason; currency: string }) {
  // The limits carry no currency of their own: they were chosen for the one in the inputs.
  const ruleCurrency = currencyIn(reason.inputs, currency);
  return (
    <li
      className={`rounded-md border p-3 ${
        reason.fired ? "border-amber-300 dark:border-amber-800" : "border-slate-200 dark:border-slate-800"
      }`}
    >
      <div className="flex flex-wrap items-center gap-2">
        <h4 className="break-all font-mono text-sm font-medium">{reason.rule}</h4>
        <span
          className={`${BADGE} ${
            reason.fired
              ? "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200"
              : "bg-slate-200 text-slate-700 dark:bg-slate-800 dark:text-slate-300"
          }`}
        >
          {reason.fired ? "fired" : "not fired"}
        </span>
      </div>
      <div className="mt-2 grid gap-x-6 gap-y-3 text-sm sm:grid-cols-2">
        <div className="min-w-0">
          <p className={LABEL}>Inputs</p>
          <Values values={reason.inputs} currency={ruleCurrency} empty="No inputs were recorded." />
        </div>
        <div className="min-w-0">
          <p className={LABEL}>Limits</p>
          <Values values={reason.thresholds} currency={ruleCurrency} empty="This rule has no limits." />
        </div>
      </div>
    </li>
  );
}

function Values({
  values,
  currency,
  empty,
  depth = 0,
}: {
  values: Record<string, unknown>;
  currency: string | null;
  empty: string;
  depth?: number;
}) {
  const entries = Object.entries(values);
  if (entries.length === 0) {
    return <p className={MUTED}>{empty}</p>;
  }
  return (
    <dl className="mt-0.5 space-y-1">
      {entries.map(([name, value]) => (
        <div key={name} className="flex flex-wrap gap-x-2">
          <dt className={`break-all font-mono text-xs leading-5 ${MUTED}`}>{name}</dt>
          <dd className="min-w-0 whitespace-pre-wrap break-words">{renderValue(name, value, currency, depth)}</dd>
        </div>
      ))}
    </dl>
  );
}

/** The contract leaves these values open, so every JSON type has a readable form here. */
function renderValue(name: string, value: unknown, currency: string | null, depth: number): ReactNode {
  if (value === null || value === undefined) {
    return <span className={MUTED}>no value</span>;
  }
  if (typeof value === "number") {
    // An average can have a fraction of a minor unit, so the exact number stays visible.
    return name.endsWith("_minor") && currency !== null
      ? `${formatMinorUnits(value, currency)} (${value} minor units)`
      : String(value);
  }
  if (typeof value === "string") {
    return value === "" ? <span className={MUTED}>empty text</span> : value;
  }
  if (typeof value !== "object") {
    return String(value);
  }
  if (depth >= MAX_NESTING) {
    return <code className="break-all font-mono text-xs">{JSON.stringify(value)}</code>;
  }
  if (Array.isArray(value)) {
    return value.length === 0 ? (
      <span className={MUTED}>empty list</span>
    ) : (
      <ul className="list-disc pl-4">
        {value.map((item: unknown, index) => (
          <li key={index}>{renderValue(name, item, currency, depth + 1)}</li>
        ))}
      </ul>
    );
  }
  const nested = value as Record<string, unknown>;
  return (
    <div className="border-l border-slate-200 pl-2 dark:border-slate-700">
      <Values values={nested} currency={currencyIn(nested, currency)} empty="empty object" depth={depth + 1} />
    </div>
  );
}

/**
 * The currency for the amounts beside it. An unknown one gives null, and the amounts stay plain
 * numbers: formatting them in another currency would show wrong money.
 */
function currencyIn(values: Record<string, unknown>, inherited: string | null): string | null {
  if (!("currency" in values)) {
    return inherited;
  }
  return CurrencyCodeValues.find((code) => code === values.currency) ?? null;
}
