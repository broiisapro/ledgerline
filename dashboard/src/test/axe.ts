import axe from "axe-core";
import { expect } from "vitest";

/**
 * Runs axe-core over the rendered app and fails the test on any violation.
 *
 * The context is `document.body` because jsdom builds a blank document that does not come from
 * `index.html`; the document-level metadata (`lang`, `title`) lives there and is not part of the
 * React tree under test. jsdom has no layout engine, so size- and contrast-dependent checks
 * report as incomplete rather than violations — the palette's WCAG AA pairings are reviewed
 * separately (see the accessibility section of the Epic 07 notes).
 */
export async function expectNoA11yViolations(): Promise<void> {
  const results = await axe.run(document.body);
  const violations = results.violations.map(
    (violation) =>
      `${violation.impact ?? "unknown"} · ${violation.id}: ${violation.help} · ${violation.nodes.length} node(s)`,
  );
  expect(violations).toEqual([]);
}
