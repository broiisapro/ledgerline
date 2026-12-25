import type { QueryClient } from "@tanstack/react-query";

/**
 * Marks everything that changes together with a payment as out of date: its timeline, the list and,
 * because a successful charge posts to the ledger, the balances and the journal. Only what is on
 * screen is read again at once.
 */
export function reloadAffectedByPayment(queryClient: QueryClient, paymentIntentId: string): Promise<unknown> {
  return Promise.all(
    [
      ["payment-timeline", paymentIntentId],
      ["payment-intents"],
      ["merchant-balances"],
      ["account-balances"],
      ["journal-entries"],
      ["trial-balance"],
    ].map((queryKey) => queryClient.invalidateQueries({ queryKey })),
  );
}
