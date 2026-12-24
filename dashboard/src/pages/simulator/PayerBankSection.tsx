import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { useEffect, useState } from "react";

import { api } from "../../api/client";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { Timestamp } from "../../components/Timestamp";

type MoneyRequest = components["schemas"]["MoneyRequest"];
type PayerAnswer = "accept" | "decline";

const PAGE_SIZE = 20;
const CHECK_INTERVAL_MS = 1000;
/** The API asks the rail about once a second, so half a minute is far more than it should need. */
const MAX_CHECKS = 30;

const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const SMALL_BUTTON =
  "rounded-md border border-slate-300 px-2 py-1 text-xs font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const ALERT = "rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300";
const REQUEST_LINK = "break-all font-mono text-xs underline focus-visible:ring-2 focus-visible:ring-sky-500";

/**
 * Answers money requests as the payer. The answer goes to the rail; the money request changes only
 * when the API has heard from the rail, so the section follows each answered request until then.
 */
export function PayerBankSection() {
  const queryClient = useQueryClient();
  const [answered, setAnswered] = useState<{ request: MoneyRequest; answer: PayerAnswer }[]>([]);

  const waiting = useInfiniteQuery({
    queryKey: ["money-requests", "waiting-for-payer"],
    initialPageParam: undefined as string | undefined,
    queryFn: async ({ pageParam }) => {
      const { data, error, response } = await api.GET("/v1/money_requests", {
        params: { query: { status: "requested", limit: PAGE_SIZE, cursor: pageParam } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/money_requests failed with ${response.status}`));
      }
      return data;
    },
    getNextPageParam: (lastPage) => lastPage.next_cursor ?? undefined,
  });
  const rows = waiting.data?.pages
    .flatMap((page) => page.data)
    .filter((request) => request.status === "requested" && !answered.some((entry) => entry.request.id === request.id));

  const sendAnswer = useMutation({
    mutationFn: async ({ request, answer }: { request: MoneyRequest; answer: PayerAnswer }) => {
      const params = { path: { id: request.id } };
      const { data, error, response } =
        answer === "accept"
          ? await api.POST("/sim-control/rail/requests/{id}/accept", { params })
          : await api.POST("/sim-control/rail/requests/{id}/decline", { params });
      if (data === undefined) {
        throw new Error(
          problemDetail(error, `POST /sim-control/rail/requests/${request.id}/${answer} failed with ${response.status}`),
        );
      }
      return data;
    },
    onSuccess: (_, sent) => setAnswered((entries) => [sent, ...entries]),
    // The request may have expired or been cancelled in the meantime; the list then drops it.
    onError: () => void queryClient.invalidateQueries({ queryKey: ["money-requests"] }),
  });

  return (
    <section aria-labelledby="sim-payer-title" className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
      <h2 id="sim-payer-title" className="text-base font-semibold">
        Payer's bank
      </h2>
      <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
        Answer a money request as the payer. The request itself changes a moment later, when the API
        has heard from the rail.
      </p>

      {waiting.isPending && (
        <p role="status" className="mt-3 text-sm text-slate-500 dark:text-slate-400">
          Loading the waiting requests…
        </p>
      )}
      {waiting.isError && (
        <p role="alert" className={`mt-3 ${ALERT}`}>
          {waiting.error instanceof Error ? waiting.error.message : "The waiting requests could not be loaded."}
        </p>
      )}
      {rows !== undefined && rows.length === 0 && (
        <p role="status" className="mt-3 text-sm text-slate-500 dark:text-slate-400">
          No {waiting.hasNextPage ? "loaded " : ""}money request is waiting for the payer.
        </p>
      )}
      {rows !== undefined && rows.length > 0 && (
        <ul aria-label="Requests waiting for the payer" className="mt-3 divide-y divide-slate-100 dark:divide-slate-800">
          {rows.map((request) => {
            const sending = sendAnswer.isPending && sendAnswer.variables.request.id === request.id;
            return (
              <li key={request.id} className="flex flex-wrap items-center gap-x-4 gap-y-2 py-2 text-sm">
                <span className="font-medium tabular-nums">{formatMinorUnits(request.amount_minor, request.currency)}</span>
                <span className="break-all">{request.payer_handle}</span>
                {request.memo !== undefined && (
                  <span className="min-w-0 break-words text-slate-600 dark:text-slate-400">{request.memo}</span>
                )}
                <RequestLink id={request.id} />
                <span className="text-xs text-slate-500 dark:text-slate-400">
                  expires <Timestamp value={request.expires_at} />
                </span>
                <span className="flex gap-2 sm:ml-auto">
                  <button
                    type="button"
                    className={SMALL_BUTTON}
                    aria-label={`${sending && sendAnswer.variables.answer === "accept" ? "Sending…" : "Accept"} ${request.id}`}
                    disabled={sendAnswer.isPending}
                    onClick={() => sendAnswer.mutate({ request, answer: "accept" })}
                  >
                    {sending && sendAnswer.variables.answer === "accept" ? "Sending…" : "Accept"}
                  </button>
                  <button
                    type="button"
                    className={SMALL_BUTTON}
                    aria-label={`${sending && sendAnswer.variables.answer === "decline" ? "Sending…" : "Decline"} ${request.id}`}
                    disabled={sendAnswer.isPending}
                    onClick={() => sendAnswer.mutate({ request, answer: "decline" })}
                  >
                    {sending && sendAnswer.variables.answer === "decline" ? "Sending…" : "Decline"}
                  </button>
                </span>
              </li>
            );
          })}
        </ul>
      )}
      {waiting.hasNextPage && (
        <button
          type="button"
          className={`${BUTTON} mt-3`}
          disabled={waiting.isFetching}
          onClick={() => void waiting.fetchNextPage()}
        >
          {waiting.isFetchingNextPage ? "Loading…" : "Load more"}
        </button>
      )}

      {sendAnswer.isError && (
        <p role="alert" className={`mt-3 ${ALERT}`}>
          {sendAnswer.variables.request.id}:{" "}
          {sendAnswer.error instanceof Error ? sendAnswer.error.message : "The answer could not be sent."}
        </p>
      )}

      {answered.length > 0 && (
        <ul aria-label="Answers sent" className="mt-3 space-y-2">
          {answered.map(({ request, answer }) => (
            <li key={request.id}>
              <AnsweredRequest request={request} answer={answer} />
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

interface Check {
  /** How often the request was read in this round, counting the reads that failed. */
  count: number;
  status: MoneyRequest["status"];
  /** Why the last read failed, or null if it worked. */
  problem: string | null;
}

/** Reads one answered request again and again until its status changes or the limit is reached. */
function AnsweredRequest({ request, answer }: { request: MoneyRequest; answer: PayerAnswer }) {
  const queryClient = useQueryClient();
  const [round, setRound] = useState(1);

  const check = useQuery({
    queryKey: ["answered-money-request", request.id, round],
    // Nothing is kept, so a new round or a new visit counts from zero.
    gcTime: 0,
    // A failed read is part of the result instead of an error, so that it counts towards the limit.
    queryFn: async ({ client, queryKey }): Promise<Check> => {
      const previous = client.getQueryData<Check>(queryKey);
      const count = (previous?.count ?? 0) + 1;
      try {
        const { data, error, response } = await api.GET("/v1/money_requests/{id}", {
          params: { path: { id: request.id } },
        });
        if (data === undefined) {
          throw new Error(problemDetail(error, `GET /v1/money_requests/${request.id} failed with ${response.status}`));
        }
        return { count, status: data.status, problem: null };
      } catch (error) {
        const problem = error instanceof Error ? error.message : "The money request could not be read.";
        return { count, status: "requested", problem };
      }
    },
    refetchInterval: ({ state }) => (isFinished(state.data) ? false : CHECK_INTERVAL_MS),
  });

  const status = check.data?.status ?? "requested";
  const changed = status !== "requested";
  const problem = check.data?.problem ?? null;

  useEffect(() => {
    if (!changed) {
      return;
    }
    void queryClient.invalidateQueries({ queryKey: ["money-request", request.id] });
    // An accepted request posts a ledger entry, so the balances and the journal change with it.
    for (const key of ["money-requests", "merchant-balances", "account-balances", "journal-entries", "trial-balance"]) {
      void queryClient.invalidateQueries({ queryKey: [key] });
    }
  }, [changed, queryClient, request.id]);

  const amount = formatMinorUnits(request.amount_minor, request.currency);

  if (changed) {
    return (
      <p role="status" className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200">
        <RequestLink id={request.id} /> for {amount} is now {status}.
      </p>
    );
  }
  if (isFinished(check.data)) {
    return (
      <div className="flex flex-wrap items-center gap-3 text-sm">
        <p role="status" className="text-amber-700 dark:text-amber-300">
          <RequestLink id={request.id} />{" "}
          {problem === null
            ? `is still requested after ${MAX_CHECKS} checks. The API has not heard from the rail yet.`
            : `could not be read: ${problem}`}
        </p>
        <button
          type="button"
          className={SMALL_BUTTON}
          aria-label={`Check again ${request.id}`}
          onClick={() => setRound((current) => current + 1)}
        >
          Check again
        </button>
      </div>
    );
  }
  return (
    <p role="status" className="text-sm text-slate-700 dark:text-slate-300">
      The rail has the payer's answer ({answer}) for <RequestLink id={request.id} />. Waiting for the API to hear
      about it; the request is still requested.
    </p>
  );
}

function isFinished(check: Check | undefined): boolean {
  return check !== undefined && (check.status !== "requested" || check.count >= MAX_CHECKS);
}

function RequestLink({ id }: { id: string }) {
  return (
    <Link to="/money-requests/$moneyRequestId" params={{ moneyRequestId: id }} className={REQUEST_LINK}>
      {id}
    </Link>
  );
}
