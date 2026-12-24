import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useEffect, useRef, useState } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { apiClockQueryKey, toLocalDateTimeInput, useApiNow } from "../../api/clock";
import { MoneyRequestCurrencyValues } from "../../api/enums.generated";
import { problemDetail } from "../../api/errors";
import type { components } from "../../api/schema";
import { Timestamp } from "../../components/Timestamp";
import { parseAmount } from "./amount";

type CreateRequest = components["schemas"]["CreateMoneyRequestRequest"];
type MoneyRequest = components["schemas"]["MoneyRequest"];
type MoneyRequestCurrency = components["schemas"]["MoneyRequestCurrency"];

/** Lets the page see that a request is being sent, so it can keep the dialog open until then. */
export const createMoneyRequestKey = ["create-money-request"] as const;

const DEFAULT_LIFETIME_MS = 7 * 24 * 60 * 60 * 1000;
const MAX_PAYER = 254;
const MAX_MEMO = 140;

const INPUT =
  "mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";

/** Whole characters, as the contract counts them: an emoji is one, not two. */
function characters(text: string): number {
  return [...text].length;
}

/**
 * The form behind "New request". It is mounted when the dialog opens, so it always starts clean.
 */
export function CreateMoneyRequestForm({
  onCreated,
  onCancel,
}: {
  onCreated: (request: MoneyRequest) => void;
  onCancel: () => void;
}) {
  const queryClient = useQueryClient();
  const { now } = useApiNow();

  const [payer, setPayer] = useState("");
  const [amount, setAmount] = useState("");
  const [currency, setCurrency] = useState<MoneyRequestCurrency>(MoneyRequestCurrencyValues[0]);
  const [memo, setMemo] = useState("");
  const [expiryChoice, setExpiryChoice] = useState<string | null>(null);
  const [submitted, setSubmitted] = useState(false);
  const unanswered = useRef<{ body: string; key: string } | null>(null);

  // The API clock keeps running after it was first read, so read it again for this form.
  useEffect(() => {
    void queryClient.invalidateQueries({ queryKey: apiClockQueryKey });
  }, [queryClient]);

  const defaultExpiry = now === null ? "" : toLocalDateTimeInput(new Date(now.getTime() + DEFAULT_LIFETIME_MS));
  const expiry = expiryChoice ?? defaultExpiry;
  const expiresAt = new Date(expiry);

  const parsedAmount = parseAmount(amount, currency);
  const payerHandle = payer.trim();
  const trimmedMemo = memo.trim();
  const memoLength = characters(trimmedMemo);

  const payerError =
    payerHandle === ""
      ? "Enter the payer, for example an email address."
      : characters(payerHandle) > MAX_PAYER
        ? `The payer can have at most ${MAX_PAYER} characters.`
        : null;
  const amountError = "error" in parsedAmount ? parsedAmount.error : null;
  const memoError = memoLength > MAX_MEMO ? `The memo can have at most ${MAX_MEMO} characters.` : null;
  const expiryError = Number.isNaN(expiresAt.getTime())
    ? "Enter a date and time."
    : now !== null && expiresAt.getTime() <= now.getTime()
      ? "The expiry must be later than the API's current time."
      : null;

  const create = useMutation({
    mutationKey: createMoneyRequestKey,
    mutationFn: async (body: CreateRequest) => {
      // A lost answer may still have created the request. Sending the same body again with the
      // same key then returns that request instead of asking the payer twice.
      const serialized = JSON.stringify(body);
      const key = unanswered.current?.body === serialized ? unanswered.current.key : newIdempotencyKey();
      unanswered.current = { body: serialized, key };
      const { data, error, response } = await api.POST("/v1/money_requests", {
        params: { header: { "Idempotency-Key": key } },
        body,
      });
      // A 409 can mean that the first try is still running, so the key is still needed.
      if (response.status < 500 && response.status !== 409) {
        unanswered.current = null;
      }
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /v1/money_requests failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (request) => {
      void queryClient.invalidateQueries({ queryKey: ["money-requests"] });
      onCreated(request);
    },
  });

  function submit(): void {
    setSubmitted(true);
    if (
      now === null ||
      create.isPending ||
      "error" in parsedAmount ||
      payerError !== null ||
      memoError !== null ||
      expiryError !== null
    ) {
      return;
    }
    create.mutate({
      payer_handle: payerHandle,
      amount_minor: parsedAmount.amountMinor,
      currency,
      memo: trimmedMemo === "" ? undefined : trimmedMemo,
      expires_at: expiresAt.toISOString(),
    });
  }

  return (
    <form
      noValidate
      className="space-y-4"
      onSubmit={(event) => {
        event.preventDefault();
        submit();
      }}
    >
      <div>
        <label htmlFor="money-request-payer" className="block text-sm font-medium">
          Payer
        </label>
        <input
          id="money-request-payer"
          type="text"
          required
          autoComplete="off"
          value={payer}
          onChange={(event) => setPayer(event.target.value)}
          placeholder="payer@example.test"
          aria-invalid={submitted && payerError !== null}
          aria-describedby="money-request-payer-error"
          className={INPUT}
        />
        <FieldError id="money-request-payer-error" message={submitted ? payerError : null} />
      </div>
      <div className="grid gap-4 sm:grid-cols-2">
        <div>
          <label htmlFor="money-request-amount" className="block text-sm font-medium">
            Amount
          </label>
          <input
            id="money-request-amount"
            type="text"
            inputMode="decimal"
            required
            autoComplete="off"
            value={amount}
            onChange={(event) => setAmount(event.target.value)}
            placeholder="25.10"
            aria-invalid={submitted && amountError !== null}
            aria-describedby="money-request-amount-error"
            className={INPUT}
          />
          <FieldError id="money-request-amount-error" message={submitted ? amountError : null} />
        </div>
        <div>
          <label htmlFor="money-request-currency" className="block text-sm font-medium">
            Currency
          </label>
          <select
            id="money-request-currency"
            value={currency}
            onChange={(event) => setCurrency(event.target.value as MoneyRequestCurrency)}
            className={INPUT}
          >
            {MoneyRequestCurrencyValues.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </div>
      </div>
      <div>
        <label htmlFor="money-request-memo" className="block text-sm font-medium">
          Memo (optional)
        </label>
        <input
          id="money-request-memo"
          type="text"
          autoComplete="off"
          value={memo}
          onChange={(event) => setMemo(event.target.value)}
          aria-invalid={memoError !== null}
          aria-describedby="money-request-memo-hint money-request-memo-error"
          className={INPUT}
        />
        <p id="money-request-memo-hint" className="mt-1 text-xs text-slate-500 dark:text-slate-400">
          The payer sees it. {memoLength} of {MAX_MEMO} characters.
        </p>
        <FieldError id="money-request-memo-error" message={memoError} />
      </div>
      <div>
        <label htmlFor="money-request-expiry" className="block text-sm font-medium">
          Expires (your local time)
        </label>
        <input
          id="money-request-expiry"
          type="datetime-local"
          required
          value={expiry}
          onChange={(event) => setExpiryChoice(event.target.value)}
          aria-invalid={now !== null && (submitted || expiryChoice !== null) && expiryError !== null}
          aria-describedby="money-request-expiry-hint money-request-expiry-error"
          className={INPUT}
        />
        <p id="money-request-expiry-hint" className="mt-1 text-xs text-slate-500 dark:text-slate-400">
          {now === null ? (
            "Reading the API clock…"
          ) : (
            <>
              The API's time is <Timestamp value={now.toISOString()} />.
            </>
          )}
        </p>
        <FieldError
          id="money-request-expiry-error"
          message={now !== null && (submitted || expiryChoice !== null) ? expiryError : null}
        />
      </div>
      {create.isError && (
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          {create.error instanceof Error ? create.error.message : "The money request could not be created."}
        </p>
      )}
      <div className="flex justify-end gap-2">
        <button type="button" className={BUTTON} onClick={onCancel} disabled={create.isPending}>
          Cancel
        </button>
        <button type="submit" className={PRIMARY_BUTTON} disabled={now === null || create.isPending}>
          {create.isPending ? "Sending…" : "Send request"}
        </button>
      </div>
    </form>
  );
}

function FieldError({ id, message }: { id: string; message: string | null }) {
  return (
    <div id={id}>
      {message !== null && (
        <p role="alert" className="mt-1 text-sm text-red-700 dark:text-red-300">
          {message}
        </p>
      )}
    </div>
  );
}
