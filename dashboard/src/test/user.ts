import userEvent from "@testing-library/user-event";

/**
 * `user-event` with its per-keystroke delay disabled. The default delay types character by
 * character with a pause after every one; under CPU load (several agents and CI runners share this
 * machine) that alone pushed whole tests past their timeout. `delay: null` keeps the event
 * sequence identical without the artificial pacing, so assertions stay exactly as strict.
 */
export function setupUser() {
  return userEvent.setup({ delay: null });
}

/**
 * Explicit async timeout for `findBy*` queries. Testing Library's 1 s default is generous on an
 * idle machine and far too tight when Vitest, Gradle and Docker compete for the same CPU.
 */
export const FIND_TIMEOUT = { timeout: 15_000 };
