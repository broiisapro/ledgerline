import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { useState } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { apiClockQueryKey, useApiNow, utcDate } from "../../api/clock";
import { CurrencyCodeValues } from "../../api/enums.generated";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { isDemoMode, sessionQueryKey, useSession } from "../../auth/session";
import { Timestamp } from "../../components/Timestamp";
import { PayerBankSection } from "./PayerBankSection";

type Currency = components["schemas"]["CurrencyCode"];
type FaultInjection = components["schemas"]["FaultInjection"];

const INPUT =
  "mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";

/** The test payment-method tokens the contract documents for `confirm`. */
const TEST_TOKENS = [
  "pm_test_visa",
  "pm_test_decline_generic",
  "pm_test_decline_insufficient_funds",
  "pm_test_timeout",
  "pm_test_dispute",
] as const;

/**
 * FR-1.29's simulator console: demo mode only. It creates a test payment through the documented
 * test tokens, advances the simulated clock, emits a settlement file, starts a reconciliation run,
 * answers money requests as the payer and edits the processor fault injection. Every action's
 * result is announced through the `role="status"` output, and the page is reachable only when the
 * session says demo mode.
 */
export function SimulatorPage() {
  const session = useSession();
  const demoMode = isDemoMode(session.data);

  if (session.isPending) {
    return (
      <section aria-labelledby="simulator-title">
        <h1 id="simulator-title" className="text-xl font-semibold tracking-tight">
          Simulator console
        </h1>
        <p role="status" className="mt-2 text-sm text-slate-500 dark:text-slate-400">
          Loading session…
        </p>
      </section>
    );
  }

  if (!demoMode) {
    return (
      <section aria-labelledby="simulator-title" className="space-y-2">
        <h1 id="simulator-title" className="text-xl font-semibold tracking-tight">
          Simulator console
        </h1>
        <p role="status" className="rounded-md border border-dashed border-slate-300 px-3 py-6 text-center text-sm text-slate-500 dark:text-slate-400 dark:border-slate-700 ">
          The simulator console is available in demo mode only.
        </p>
      </section>
    );
  }

  return <DemoConsole />;
}

function DemoConsole() {
  const queryClient = useQueryClient();
  const clock = useApiNow();

  const [amount, setAmount] = useState(1000);
  const [currency, setCurrency] = useState<Currency>("CAD");
  const [token, setToken] = useState<string>("pm_test_visa");
  const [paymentResult, setPaymentResult] = useState<components["schemas"]["PaymentIntent"] | null>(null);

  const [durationSeconds, setDurationSeconds] = useState(3600);
  const [clockResult, setClockResult] = useState<components["schemas"]["SimClock"] | null>(null);

  const [settlementDateChoice, setSettlementDateChoice] = useState<string | null>(null);
  const defaultSettlementDate = clock.now === null ? "" : utcDate(clock.now);
  const settlementDate = settlementDateChoice ?? defaultSettlementDate;
  const [settlementResult, setSettlementResult] = useState<components["schemas"]["SimSettlementResult"] | null>(null);
  const [reconResult, setReconResult] = useState<components["schemas"]["ReconciliationRun"] | null>(null);
  const [resetResult, setResetResult] = useState<components["schemas"]["DemoResetResult"] | null>(null);

  const faults = useQuery({
    queryKey: ["sim-faults"],
    queryFn: async () => {
      const { data, error, response } = await api.GET("/sim-control/faults");
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /sim-control/faults failed with ${response.status}`));
      }
      return data;
    },
  });
  const [faultEdits, setFaultEdits] = useState<Partial<FaultInjection>>({});
  const faultForm: Partial<FaultInjection> | undefined = faults.data === undefined ? undefined : { ...faults.data, ...faultEdits };

  const createPayment = useMutation({
    mutationFn: async () => {
      const created = await api.POST("/v1/payment_intents", {
        params: { header: { "Idempotency-Key": newIdempotencyKey() } },
        body: { amount_minor: amount, currency },
      });
      if (created.data === undefined) {
        throw new Error(problemDetail(created.error, `POST /v1/payment_intents failed with ${created.response.status}`));
      }
      const confirmed = await api.POST("/v1/payment_intents/{id}/confirm", {
        params: { path: { id: created.data.id }, header: { "Idempotency-Key": newIdempotencyKey() } },
        body: { payment_method: token },
      });
      if (confirmed.data === undefined) {
        throw new Error(
          problemDetail(confirmed.error, `POST /v1/payment_intents/${created.data.id}/confirm failed with ${confirmed.response.status}`),
        );
      }
      return confirmed.data;
    },
    onSuccess: (intent) => {
      setPaymentResult(intent);
      void queryClient.invalidateQueries({ queryKey: ["payment-intents"] });
      void queryClient.invalidateQueries({ queryKey: ["trial-balance"] });
    },
  });

  const advanceClock = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.POST("/sim-control/clock/advance", {
        body: { duration_seconds: durationSeconds },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /sim-control/clock/advance failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (clock) => {
      setClockResult(clock);
      // The API is the clock's source of truth: publish the new instant to every
      // page's default dates and let the data that depends on time refetch.
      queryClient.setQueryData(apiClockQueryKey, clock.now);
      void queryClient.invalidateQueries({ queryKey: ["merchant-balances"] });
      void queryClient.invalidateQueries({ queryKey: ["payment-intents"] });
      void queryClient.invalidateQueries({ queryKey: ["money-requests"] });
    },
  });

  const runSettlement = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.POST("/sim-control/settlement/run", {
        body: { settlement_date: settlementDate },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /sim-control/settlement/run failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (result) => {
      setSettlementResult(result);
    },
  });

  const runReconciliation = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.POST("/v1/reconciliation/runs", {
        params: { header: { "Idempotency-Key": newIdempotencyKey() } },
        body: { settlement_date: settlementDate },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /v1/reconciliation/runs failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (run) => {
      setReconResult(run);
      void queryClient.invalidateQueries({ queryKey: ["reconciliation-runs"] });
    },
  });

  const resetDemo = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.POST("/sim-control/demo/reset");
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /sim-control/demo/reset failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: async (result) => {
      setResetResult(result);
      await queryClient.invalidateQueries({ queryKey: ["payment-intents"] });
      await queryClient.invalidateQueries({ queryKey: ["trial-balance"] });
      await queryClient.invalidateQueries({ queryKey: ["money-requests"] });
      await queryClient.invalidateQueries({ queryKey: sessionQueryKey });
    },
  });

  const saveFaults = useMutation({
    mutationFn: async () => {
      if (faultForm === undefined) {
        throw new Error("fault settings are not loaded yet");
      }
      const { data, error, response } = await api.PUT("/sim-control/faults", {
        body: {
          decline_rate: faultForm.decline_rate ?? 0,
          timeout_rate: faultForm.timeout_rate ?? 0,
          error_rate: faultForm.error_rate ?? 0,
          latency_p50_ms: faultForm.latency_p50_ms ?? 0,
          latency_p99_ms: faultForm.latency_p99_ms ?? 0,
          settlement_drop_rate: faultForm.settlement_drop_rate ?? 0,
          settlement_duplicate_rate: faultForm.settlement_duplicate_rate ?? 0,
          settlement_amount_skew_minor: faultForm.settlement_amount_skew_minor ?? 0,
          settlement_phantom_count: faultForm.settlement_phantom_count ?? 0,
          payout_failure_rate: faultForm.payout_failure_rate ?? 0,
          seed: faultForm.seed ?? 0,
        },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `PUT /sim-control/faults failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: ["sim-faults"] });
      setFaultEdits({});
    },
  });

  return (
    <section aria-labelledby="simulator-title" className="space-y-6">
      <div>
        <h1 id="simulator-title" className="text-xl font-semibold tracking-tight">
          Simulator console
        </h1>
        <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
          Demo mode only. Drives the simulated processor and clock; the same fault settings and
          seed always produce the same outcomes.
        </p>
      </div>

      <section aria-labelledby="sim-payment-title" className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <h2 id="sim-payment-title" className="text-base font-semibold">
          Create a test payment
        </h2>
        <form
          className="mt-3 grid gap-3 sm:grid-cols-3"
          onSubmit={(event) => {
            event.preventDefault();
            if (amount >= 1) {
              createPayment.mutate();
            }
          }}
        >
          <div>
            <label htmlFor="sim-amount" className="block text-sm font-medium">
              Amount (minor units)
            </label>
            <input
              id="sim-amount"
              type="number"
              min={1}
              required
              value={amount}
              onChange={(event) => setAmount(Number.parseInt(event.target.value, 10) || 0)}
              className={INPUT}
            />
          </div>
          <div>
            <label htmlFor="sim-currency" className="block text-sm font-medium">
              Currency
            </label>
            <select
              id="sim-currency"
              value={currency}
              onChange={(event) => setCurrency(event.target.value as Currency)}
              className={INPUT}
            >
              {CurrencyCodeValues.map((value) => (
                <option key={value} value={value}>
                  {value}
                </option>
              ))}
            </select>
          </div>
          <div>
            <label htmlFor="sim-token" className="block text-sm font-medium">
              Test payment method
            </label>
            <select id="sim-token" value={token} onChange={(event) => setToken(event.target.value)} className={INPUT}>
              {TEST_TOKENS.map((value) => (
                <option key={value} value={value}>
                  {value}
                </option>
              ))}
            </select>
          </div>
          <div className="sm:col-span-3">
            <button type="submit" className={PRIMARY_BUTTON} disabled={createPayment.isPending || amount < 1}>
              {createPayment.isPending ? "Creating…" : "Create payment"}
            </button>
          </div>
        </form>
        {createPayment.isError && (
          <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {createPayment.error instanceof Error ? createPayment.error.message : "The payment could not be created."}
          </p>
        )}
        {paymentResult !== null && (
          <div role="status" className="mt-3 rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200">
            <p>
              {formatMinorUnits(paymentResult.amount_minor, paymentResult.currency)} → {paymentResult.state}
              {paymentResult.failure_code !== undefined ? ` (${paymentResult.failure_code})` : ""}
            </p>
            <p className="mt-1">
              <Link
                to="/payments/$paymentIntentId"
                params={{ paymentIntentId: paymentResult.id }}
                className="font-mono text-xs underline focus-visible:ring-2 focus-visible:ring-sky-500"
              >
                {paymentResult.id}
              </Link>
            </p>
          </div>
        )}
      </section>

      <section aria-labelledby="sim-clock-title" className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <h2 id="sim-clock-title" className="text-base font-semibold">
          Simulated clock
        </h2>
        <p role="status" className="mt-2 text-sm text-slate-700 dark:text-slate-300">
          Simulated now:{" "}
          {clock.now === null ? (
            "reading the API clock…"
          ) : (
            <Timestamp value={clock.now.toISOString()} className="font-medium" />
          )}
        </p>
        <form
          className="mt-3 flex flex-wrap items-end gap-3"
          onSubmit={(event) => {
            event.preventDefault();
            advanceClock.mutate();
          }}
        >
          <div>
            <label htmlFor="sim-duration" className="block text-sm font-medium">
              Advance by (seconds)
            </label>
            <input
              id="sim-duration"
              type="number"
              min={1}
              max={31536000}
              required
              value={durationSeconds}
              onChange={(event) => setDurationSeconds(Number.parseInt(event.target.value, 10) || 0)}
              className={INPUT}
            />
          </div>
          <button type="submit" className={PRIMARY_BUTTON} disabled={advanceClock.isPending || durationSeconds < 1}>
            {advanceClock.isPending ? "Advancing…" : "Advance clock"}
          </button>
          <button type="button" className={BUTTON} onClick={() => setDurationSeconds(3600)}>
            1 hour
          </button>
          <button type="button" className={BUTTON} onClick={() => setDurationSeconds(86400)}>
            1 day
          </button>
        </form>
        {advanceClock.isError && (
          <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {advanceClock.error instanceof Error ? advanceClock.error.message : "The clock could not be advanced."}
          </p>
        )}
        {clockResult !== null && (
          <p role="status" className="mt-3 text-sm text-slate-700 dark:text-slate-300">
            Clock advanced by {clockResult.advanced_seconds ?? durationSeconds} s; now <Timestamp value={clockResult.now} />.
          </p>
        )}
      </section>

      <section aria-labelledby="sim-settlement-title" className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <h2 id="sim-settlement-title" className="text-base font-semibold">
          Settlement and reconciliation
        </h2>
        <div className="mt-3 flex flex-wrap items-end gap-3">
          <div>
            <label htmlFor="sim-settlement-date" className="block text-sm font-medium">
              Settlement date (UTC)
            </label>
            <input
              id="sim-settlement-date"
              type="date"
              required
              value={settlementDate}
              onChange={(event) => setSettlementDateChoice(event.target.value)}
              className={INPUT}
            />
          </div>
          <button
            type="button"
            className={PRIMARY_BUTTON}
            disabled={runSettlement.isPending || settlementDate === ""}
            onClick={() => runSettlement.mutate()}
          >
            {runSettlement.isPending ? "Running…" : "Run settlement"}
          </button>
          <button
            type="button"
            className={PRIMARY_BUTTON}
            disabled={runReconciliation.isPending || settlementDate === ""}
            onClick={() => runReconciliation.mutate()}
          >
            {runReconciliation.isPending ? "Running…" : "Run reconciliation"}
          </button>
        </div>
        {runSettlement.isError && (
          <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {runSettlement.error instanceof Error ? runSettlement.error.message : "The settlement file could not be written."}
          </p>
        )}
        {settlementResult !== null && (
          <p role="status" className="mt-3 text-sm text-slate-700 dark:text-slate-300">
            Settlement file for {settlementResult.settlement_date}: {settlementResult.records_written} record(s).
          </p>
        )}
        {runReconciliation.isError && (
          <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {runReconciliation.error instanceof Error ? runReconciliation.error.message : "The reconciliation run could not start."}
          </p>
        )}
        {reconResult !== null && (
          <p role="status" className="mt-3 text-sm text-slate-700 dark:text-slate-300">
            Reconciliation {reconResult.id}: {reconResult.matched_count} matched, {reconResult.breaks_count} break(s).{" "}
            <Link to="/reconciliation" className="underline focus-visible:ring-2 focus-visible:ring-sky-500">
              View runs
            </Link>
          </p>
        )}
      </section>

      {/* A new epoch is a new merchant, so answers sent for the old one are dropped. */}
      <PayerBankSection key={resetResult?.merchant_id ?? "first-epoch"} />

      <section aria-labelledby="sim-faults-title" className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <h2 id="sim-faults-title" className="text-base font-semibold">
          Processor fault injection
        </h2>
        {faults.isPending ? (
          <p role="status" className="mt-2 text-sm text-slate-500 dark:text-slate-400">
            Loading fault settings…
          </p>
        ) : faults.isError || faultForm === undefined ? (
          <p role="alert" className="mt-2 text-sm text-red-700 dark:text-red-300">
            {faults.error instanceof Error ? faults.error.message : "The fault settings could not be loaded."}
          </p>
        ) : (
          <form
            className="mt-3 grid gap-3 sm:grid-cols-3"
            onSubmit={(event) => {
              event.preventDefault();
              saveFaults.mutate();
            }}
          >
            <FaultField id="fault-decline" label="Decline rate (0-1)" step="0.01" value={faultForm.decline_rate ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, decline_rate: value }))} />
            <FaultField id="fault-timeout" label="Timeout rate (0-1)" step="0.01" value={faultForm.timeout_rate ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, timeout_rate: value }))} />
            <FaultField id="fault-error" label="Error rate (0-1)" step="0.01" value={faultForm.error_rate ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, error_rate: value }))} />
            <FaultField id="fault-p50" label="Latency p50 (ms)" value={faultForm.latency_p50_ms ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, latency_p50_ms: value }))} />
            <FaultField id="fault-p99" label="Latency p99 (ms)" value={faultForm.latency_p99_ms ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, latency_p99_ms: value }))} />
            <FaultField id="fault-seed" label="Seed" value={faultForm.seed ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, seed: value }))} />
            <FaultField id="fault-drop" label="Settlement drop rate (0-1)" step="0.01" value={faultForm.settlement_drop_rate ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, settlement_drop_rate: value }))} />
            <FaultField id="fault-duplicate" label="Settlement duplicate rate (0-1)" step="0.01" value={faultForm.settlement_duplicate_rate ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, settlement_duplicate_rate: value }))} />
            <FaultField id="fault-skew" label="Settlement amount skew (minor units)" value={faultForm.settlement_amount_skew_minor ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, settlement_amount_skew_minor: value }))} />
            <FaultField id="fault-phantom" label="Settlement phantom records" value={faultForm.settlement_phantom_count ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, settlement_phantom_count: value }))} />
            <FaultField id="fault-payout-failure" label="Payout failure rate (0-1)" step="0.01" value={faultForm.payout_failure_rate ?? 0} onChange={(value) => setFaultEdits((edits) => ({ ...edits, payout_failure_rate: value }))} />
            <div className="sm:col-span-3">
              <button type="submit" className={PRIMARY_BUTTON} disabled={saveFaults.isPending}>
                {saveFaults.isPending ? "Saving…" : "Save fault settings"}
              </button>
              <button
                type="button"
                className={`${BUTTON} ml-2`}
                onClick={() =>
                  setFaultEdits((edits) => ({
                    ...edits,
                    decline_rate: 0,
                    timeout_rate: 0,
                    error_rate: 0,
                    settlement_drop_rate: 0,
                    settlement_duplicate_rate: 0,
                    settlement_amount_skew_minor: 0,
                    settlement_phantom_count: 0,
                    payout_failure_rate: 0,
                  }))
                }
              >
                Disable injection
              </button>
            </div>
          </form>
        )}
        {saveFaults.isError && (
          <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {saveFaults.error instanceof Error ? saveFaults.error.message : "The fault settings could not be saved."}
          </p>
        )}
        {saveFaults.isSuccess && (
          <p role="status" className="mt-3 text-sm text-emerald-800 dark:text-emerald-200">
            Fault settings saved; the same seed reproduces the same outcomes.
          </p>
        )}
      </section>

      <section aria-labelledby="sim-reset-title" className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <h2 id="sim-reset-title" className="text-base font-semibold">
          Demo data
        </h2>
        <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
          Starts a fresh demo merchant epoch and seeds it deterministically. The journal is
          append-only, so older epochs stay in the database and are never edited; the demo login
          moves to the new one.
        </p>
        <button
          type="button"
          className={`${PRIMARY_BUTTON} mt-3`}
          disabled={resetDemo.isPending}
          onClick={() => resetDemo.mutate()}
        >
          {resetDemo.isPending ? "Resetting…" : "Reset demo data"}
        </button>
        {resetDemo.isError && (
          <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {resetDemo.error instanceof Error ? resetDemo.error.message : "The demo data could not be reset."}
          </p>
        )}
        {resetResult !== null && (
          <p role="status" className="mt-3 rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200">
            New demo epoch <code className="font-mono text-xs">{resetResult.merchant_id}</code> with{" "}
            {resetResult.seeded_payment_intents} seeded payments; the previous epoch is kept
            {resetResult.previous_merchant_id === null || resetResult.previous_merchant_id === undefined
              ? "."
              : ` (${resetResult.previous_merchant_id}).`}
          </p>
        )}
      </section>
    </section>
  );
}

function FaultField({
  id,
  label,
  value,
  onChange,
  step,
}: {
  id: string;
  label: string;
  value: number;
  onChange: (value: number) => void;
  step?: string;
}) {
  return (
    <div>
      <label htmlFor={id} className="block text-sm font-medium">
        {label}
      </label>
      <input
        id={id}
        type="number"
        min={0}
        step={step ?? "1"}
        value={value}
        onChange={(event) => onChange(Number.parseFloat(event.target.value) || 0)}
        className={INPUT}
      />
    </div>
  );
}
