import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useEffect, useRef, useState } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { problemDetail } from "../../api/errors";
import { formatMinorUnits } from "../../api/format";
import type { components } from "../../api/schema";
import { Dialog } from "../../components/Dialog";
import { ReviewStatusBadge } from "../../components/ReviewStatusBadge";
import { reloadAffectedByPayment } from "./reload";

type PaymentIntent = components["schemas"]["PaymentIntent"];
type Decision = components["schemas"]["ReviewPaymentIntentRequest"]["decision"];

const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";
const DANGER_BUTTON =
  "rounded-md bg-red-600 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-red-700 focus-visible:ring-2 focus-visible:ring-red-500 disabled:opacity-50";

const NOTICE = "rounded-md px-3 py-2 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500";
const NOTICE_STYLES = {
  success: "bg-emerald-50 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200",
  neutral: "bg-amber-50 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  error: "bg-red-50 text-red-700 dark:bg-red-950 dark:text-red-300",
};

interface Notice {
  tone: keyof typeof NOTICE_STYLES;
  text: string;
}

/** An answer from the API, as opposed to a request that never got one. */
class ReviewRefused extends Error {
  constructor(
    message: string,
    readonly status: number,
  ) {
    super(message);
  }
}

/** An approval only starts the charge, so the text follows the state that came back. */
function outcome(decision: Decision, payment: PaymentIntent): Notice {
  if (decision === "reject") {
    return payment.state === "failed"
      ? { tone: "success", text: "Rejected. The payment failed and the card was not charged." }
      : { tone: "neutral", text: `Rejected. The payment is now ${payment.state}.` };
  }
  switch (payment.state) {
    case "succeeded":
      return { tone: "success", text: "Approved. The payment succeeded." };
    case "failed":
      return {
        tone: "error",
        text: `Approved, but the payment failed${payment.failure_code === undefined ? "" : `: ${payment.failure_code}`}.`,
      };
    case "processing":
      return { tone: "neutral", text: "Approved. The payment is still processing, so the result is not known yet." };
    default:
      return { tone: "neutral", text: `Approved. The payment is now ${payment.state}.` };
  }
}

/**
 * The review of a payment the risk check has held: its status, and Approve and Reject while it is
 * pending. The message outlives the buttons, because the answer that removes them is also the one
 * that needs explaining.
 */
export function ReviewPanel({ payment }: { payment: PaymentIntent }) {
  const queryClient = useQueryClient();
  const [asking, setAsking] = useState<Decision | null>(null);
  const [problem, setProblem] = useState<Notice | null>(null);
  const [decided, setDecided] = useState<{ decision: Decision; answer: PaymentIntent } | null>(null);
  const noticeRef = useRef<HTMLParagraphElement>(null);
  // The disabled button arrives with the next render, which is too late for a fast second click.
  const sending = useRef(false);

  function reload(): Promise<unknown> {
    return Promise.all([
      queryClient.invalidateQueries({ queryKey: ["payment-intent", payment.id] }),
      reloadAffectedByPayment(queryClient, payment.id),
    ]);
  }

  const review = useMutation({
    mutationFn: async (decision: Decision) => {
      const { data, error, response } = await api.POST("/v1/payment_intents/{id}/review", {
        params: { path: { id: payment.id }, header: { "Idempotency-Key": newIdempotencyKey() } },
        body: { decision },
      });
      if (data === undefined) {
        throw new ReviewRefused(
          problemDetail(error, `POST /v1/payment_intents/${payment.id}/review failed with ${response.status}`),
          response.status,
        );
      }
      return data;
    },
    onSuccess: (answer, decision) => {
      // Shown at once, so the buttons can't come back while the reload is on its way.
      queryClient.setQueryData(["payment-intent", payment.id], answer);
      setDecided({ decision, answer });
      setAsking(null);
      void reload();
    },
    onError: async (error) => {
      if (error instanceof ReviewRefused) {
        setProblem({ tone: "error", text: error.message });
        if (error.status === 409) {
          setAsking(null);
        }
      } else {
        setProblem({
          tone: "error",
          text: "No answer arrived, so the decision may or may not have been saved. Repeating the same decision is safe.",
        });
      }
      // The decision may have been saved even when the answer is an error. Waiting for the reload
      // keeps the buttons disabled until the page knows.
      await reload();
    },
    onSettled: () => {
      sending.current = false;
    },
  });

  const pending = payment.review_status === "pending";
  const dialogOpen = asking !== null && (pending || review.isPending);

  let notice = problem;
  if (notice === null && decided !== null) {
    // Follows the payment, so "still processing" doesn't stay on screen after the charge is done.
    // For one render the payment can still be the one from before the decision.
    notice = outcome(decided.decision, pending ? decided.answer : payment);
  } else if (notice === null && asking !== null && !dialogOpen) {
    notice = {
      tone: "neutral",
      text: "This payment was decided somewhere else in the meantime. Your decision was not sent.",
    };
  }
  const noticeShown = notice !== null && !dialogOpen;

  useEffect(() => {
    // The button that had the focus is gone or about to go; the message is where to read on. Only
    // when it appears: a later change of its text must not take the focus from somewhere else.
    if (noticeShown) {
      noticeRef.current?.focus();
    }
  }, [noticeShown]);

  function ask(decision: Decision): void {
    setProblem(null);
    setAsking(decision);
  }

  function close(): void {
    setAsking(null);
    setProblem(null);
  }

  function send(decision: Decision): void {
    if (sending.current) {
      return;
    }
    sending.current = true;
    setProblem(null);
    review.mutate(decision);
  }

  if (payment.review_status === undefined && notice === null) {
    return null;
  }

  const amount = formatMinorUnits(payment.amount_minor, payment.currency);

  return (
    <section aria-labelledby="review-title" className="space-y-3">
      <div className="flex flex-wrap items-center gap-3">
        <h2 id="review-title" className="text-lg font-semibold tracking-tight">
          Review
        </h2>
        {payment.review_status !== undefined && <ReviewStatusBadge status={payment.review_status} />}
      </div>

      {notice !== null && !dialogOpen && (
        <p
          ref={noticeRef}
          tabIndex={-1}
          role={notice.tone === "error" ? "alert" : "status"}
          className={`${NOTICE} ${NOTICE_STYLES[notice.tone]}`}
        >
          {notice.text}
        </p>
      )}

      {pending && (
        <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
          <p className="text-sm text-slate-600 dark:text-slate-400">
            This payment is waiting for a decision. The card has not been charged.
          </p>
          <div className="flex gap-2">
            <button type="button" className={BUTTON} disabled={review.isPending} onClick={() => ask("reject")}>
              Reject
            </button>
            <button type="button" className={PRIMARY_BUTTON} disabled={review.isPending} onClick={() => ask("approve")}>
              Approve
            </button>
          </div>
        </div>
      )}

      <Dialog open={dialogOpen} title={asking === "reject" ? "Reject payment" : "Approve payment"} onClose={close}>
        <p className="text-sm text-slate-600 dark:text-slate-400">
          {asking === "reject"
            ? `This fails the payment of ${amount}. The processor is never called and the card is not charged.`
            : `This charges the card once, for ${amount}. The processor can still decline it.`}{" "}
          You can't change the decision afterwards.
        </p>
        {notice !== null && (
          <p role="alert" className={`mt-3 ${NOTICE} ${NOTICE_STYLES[notice.tone]}`}>
            {notice.text}
          </p>
        )}
        <div className="mt-5 flex justify-end gap-2">
          <button type="button" className={BUTTON} disabled={review.isPending} onClick={close}>
            Cancel
          </button>
          {asking === "reject" ? (
            <button type="button" className={DANGER_BUTTON} disabled={review.isPending} onClick={() => send("reject")}>
              {review.isPending ? "Rejecting…" : "Reject payment"}
            </button>
          ) : (
            <button type="button" className={PRIMARY_BUTTON} disabled={review.isPending} onClick={() => send("approve")}>
              {review.isPending ? "Approving…" : "Approve and charge"}
            </button>
          )}
        </div>
      </Dialog>
    </section>
  );
}
