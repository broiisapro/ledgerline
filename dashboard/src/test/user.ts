import { waitFor } from "@testing-library/react";
import userEvent, { type UserEvent } from "@testing-library/user-event";
import { expect } from "vitest";

/**
 * `user-event` with its per-keystroke delay disabled. The default delay types character by
 * character with a pause after every one; under CPU load (several agents and CI runners share this
 * machine) that alone pushed whole tests past their timeout. `delay: null` keeps the event
 * sequence identical without the artificial pacing, so assertions stay exactly as strict.
 */
export function setupUser(): UserEvent {
  return userEvent.setup({ delay: null });
}

/**
 * Explicit async timeout for `findBy*` queries and `waitFor`. Testing Library's 1 s default is
 * generous on an idle machine and far too tight when Vitest, Gradle and Docker compete for the
 * same CPU; the assertions stay exactly as strict, they just stop failing on a busy machine.
 */
export const FIND_TIMEOUT = { timeout: 15_000 };

/**
 * Clicks a control only once it is enabled. The pager buttons disable themselves while their
 * query is in flight, and `user-event` treats a click on a disabled element as a no-op rather
 * than an error: a test that clicks too early then waits for a page the app never fetched. Waiting
 * on the button's own state is the specific condition to synchronise with, not a sleep.
 */
export async function clickWhenEnabled(user: UserEvent, element: HTMLElement): Promise<void> {
  await waitFor(() => expect(element).toBeEnabled(), FIND_TIMEOUT);
  await user.click(element);
}
