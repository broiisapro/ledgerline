import { focusManager } from "@tanstack/react-query";
import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { components } from "../../api/schema";
import { specExamples } from "../../mocks/handlers.generated";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { expectNoA11yViolations } from "../../test/axe";
import { clickWhenEnabled, FIND_TIMEOUT, setupUser } from "../../test/user";

type RiskRules = components["schemas"]["RiskRules"];
type RiskBacktestResult = components["schemas"]["RiskBacktestResult"];

const ACTIVE = specExamples.getRiskRules as RiskRules;
const RESULT = specExamples.runRiskBacktest as RiskBacktestResult;
const CANDIDATE = 'version: "candidate-1"\nthresholds:\n  review: 40\n  block: 90\n';

interface SentRequest {
  body: unknown;
  csrf: string | null;
  idempotencyKey: string | null;
}

/** Answers every run with `answer` and records what was sent. */
function captureRuns(answer: () => Response | Promise<Response> = () => HttpResponse.json(RESULT)): SentRequest[] {
  const sent: SentRequest[] = [];
  server.use(
    http.post("/v1/risk/backtest", async ({ request }) => {
      sent.push({
        body: await request.json(),
        csrf: request.headers.get("X-CSRF-Token"),
        idempotencyKey: request.headers.get("Idempotency-Key"),
      });
      return answer();
    }),
  );
  return sent;
}

function problem(status: number, code: string, detail: string): Response {
  return HttpResponse.json(
    { type: `https://ledgerline.test/problems/${code}`, title: code, status, code, detail, request_id: "req_test" },
    { status, headers: { "content-type": "application/problem+json" } },
  );
}

/** A promise the test settles itself, to hold an answer back. */
function deferred() {
  let release: () => void = () => undefined;
  const promise = new Promise<void>((resolve) => {
    release = resolve;
  });
  return { promise, release };
}

async function openPage() {
  renderApp("/risk-backtest");
  await signIn();
  await screen.findByRole("heading", { name: "Risk backtest" }, FIND_TIMEOUT);
  return setupUser();
}

/** Opens the page and waits for the active rules and the API's clock. */
async function openReadyPage() {
  const user = await openPage();
  await waitFor(() => expect(rulesField()).toHaveValue(ACTIVE.rules_yaml), FIND_TIMEOUT);
  await waitFor(() => expect(screen.getByLabelText("To")).not.toHaveValue(""), FIND_TIMEOUT);
  return user;
}

function rulesField(): HTMLElement {
  return screen.getByLabelText("Rules (YAML)");
}

function runButton(): HTMLElement {
  return screen.getByRole("button", { name: "Run backtest" });
}

function setDay(label: "From" | "To", day: string): void {
  fireEvent.change(screen.getByLabelText(label), { target: { value: day } });
}

function setRules(text: string): void {
  fireEvent.change(rulesField(), { target: { value: text } });
}

/** The value shown for a term of the result's description list. */
function figure(term: string): HTMLElement {
  const value = screen.getByText(term, { selector: "dt" }).nextElementSibling;
  if (!(value instanceof HTMLElement)) {
    throw new Error(`${term} has no value`);
  }
  return value;
}

async function findResult(): Promise<HTMLElement> {
  return screen.findByRole("region", { name: "Result" }, FIND_TIMEOUT);
}

afterEach(() => {
  vi.useRealTimers();
  focusManager.setFocused(undefined);
});

describe("risk backtest form", () => {
  it("shows the active rules with their version and says that nothing changes", async () => {
    await openReadyPage();

    expect(screen.getByText(`Active rules: version ${ACTIVE.version}`)).toBeInTheDocument();
    expect(screen.getByText(/A backtest changes nothing/)).toBeInTheDocument();
    await expectNoA11yViolations();
  });

  it("sends the last day of a month as the start of the next month", async () => {
    const sent = captureRuns();
    const user = await openReadyPage();

    setRules(CANDIDATE);
    setDay("From", "2026-10-01");
    setDay("To", "2026-10-31");
    await clickWhenEnabled(user, runButton());
    await findResult();

    expect(sent).toHaveLength(1);
    expect(sent[0]?.body).toEqual({
      rules_yaml: CANDIDATE,
      from: "2026-10-01T00:00:00Z",
      to: "2026-11-01T00:00:00Z",
    });
    expect(sent[0]?.csrf).toBe("csrf_mock_9y2m4vq7xk1p");
    expect(sent[0]?.idempotencyKey).toMatch(/^ik_/);
  });

  it("allows a range of one day", async () => {
    const sent = captureRuns();
    const user = await openReadyPage();

    setDay("From", "2026-12-31");
    setDay("To", "2026-12-31");
    await clickWhenEnabled(user, runButton());
    await findResult();

    expect(sent[0]?.body).toMatchObject({ from: "2026-12-31T00:00:00Z", to: "2027-01-01T00:00:00Z" });
  });

  it("defaults to the last 30 UTC days of the API's clock, not the browser's", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(new Date("2026-07-04T10:00:00Z"));
    const clockAnswer = deferred();
    server.use(
      http.get("/v1/balances", async () => {
        await clockAnswer.promise;
        return HttpResponse.json({ as_of: "2026-10-31T23:30:00Z", data: [] });
      }),
    );
    const sent = captureRuns();
    const user = await openPage();
    await waitFor(() => expect(rulesField()).toHaveValue(ACTIVE.rules_yaml), FIND_TIMEOUT);

    expect(screen.getByLabelText("From")).toHaveValue("");
    expect(screen.getByLabelText("To")).toHaveValue("");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(runButton()).toBeDisabled();

    clockAnswer.release();
    await waitFor(() => expect(screen.getByLabelText("To")).toHaveValue("2026-10-31"), FIND_TIMEOUT);
    expect(screen.getByLabelText("From")).toHaveValue("2026-10-02");

    await clickWhenEnabled(user, runButton());
    await findResult();
    expect(sent[0]?.body).toEqual({
      rules_yaml: ACTIVE.rules_yaml,
      from: "2026-10-02T00:00:00Z",
      to: "2026-11-01T00:00:00Z",
    });
  });

  it("refuses a reversed or an empty range", async () => {
    await openReadyPage();

    setDay("From", "2026-10-02");
    setDay("To", "2026-10-01");
    expect(screen.getByRole("alert")).toHaveTextContent("The first day must not be after the last day.");
    expect(runButton()).toBeDisabled();
    await expectNoA11yViolations();

    setDay("To", "");
    expect(screen.getByRole("alert")).toHaveTextContent("Choose both a first and a last day.");
    expect(runButton()).toBeDisabled();

    setDay("To", "2026-10-02");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(runButton()).toBeEnabled();
  });

  it("keeps text typed before the active rules arrive", async () => {
    const rulesAnswer = deferred();
    server.use(
      http.get("/v1/risk/rules", async () => {
        await rulesAnswer.promise;
        return HttpResponse.json(ACTIVE);
      }),
    );
    const user = await openPage();
    expect(screen.getByText("Loading the active rules…")).toBeInTheDocument();

    await user.click(rulesField());
    await user.paste(CANDIDATE);
    rulesAnswer.release();

    expect(await screen.findByText(/^Active rules: version 2026-12-24/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(rulesField()).toHaveValue(CANDIDATE);
  });

  it("keeps edited and emptied text through a refetch, until it is reset", async () => {
    let current = ACTIVE;
    server.use(http.get("/v1/risk/rules", () => HttpResponse.json(current)));
    const user = await openReadyPage();
    const refetch = () =>
      act(() => {
        focusManager.setFocused(false);
        focusManager.setFocused(true);
      });

    setRules(CANDIDATE);
    current = { version: "2026-12-25", rules_yaml: 'version: "2026-12-25"\n' };
    refetch();
    expect(await screen.findByText(/version 2026-12-25/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(rulesField()).toHaveValue(CANDIDATE);

    setRules("");
    current = { version: "2026-12-26", rules_yaml: 'version: "2026-12-26"\n' };
    refetch();
    expect(await screen.findByText(/version 2026-12-26/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(rulesField()).toHaveValue("");
    expect(screen.getByRole("alert")).toHaveTextContent("Enter a rules file.");

    await user.click(screen.getByRole("button", { name: "Reset to the active rules" }));
    expect(rulesField()).toHaveValue(current.rules_yaml);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("accepts 65,536 characters and refuses one more", async () => {
    await openReadyPage();

    // An emoji is one character for the contract and two for `length`.
    setRules(`${"a".repeat(65_535)}😀`);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(runButton()).toBeEnabled();

    setRules("a".repeat(65_537));
    expect(screen.getByRole("alert")).toHaveTextContent("The rules file has 65,537 characters. The limit is 65,536.");
    expect(rulesField()).toHaveAccessibleDescription(/The limit is 65,536/);
    expect(runButton()).toBeDisabled();
  });
});

describe("risk backtest result", () => {
  it("shows counts, shares, precision and recall", async () => {
    captureRuns();
    const user = await openReadyPage();
    await clickWhenEnabled(user, runButton());
    const result = await findResult();

    expect(figure("Payments evaluated")).toHaveTextContent("1,200");
    expect(figure("Decided differently")).toHaveTextContent("37 (3.1%)");
    expect(within(result).getByRole("row", { name: "Allow 1,105 92.1%" })).toBeInTheDocument();
    expect(within(result).getByRole("row", { name: "Hold for review 58 4.8%" })).toBeInTheDocument();
    expect(within(result).getByRole("row", { name: "Block 37 3.1%" })).toBeInTheDocument();
    expect(figure("Precision")).toHaveTextContent(/^91\.0%.*simulated traffic/);
    expect(figure("Recall")).toHaveTextContent(/^84\.0%.*simulated traffic/);
    await expectNoA11yViolations();
  });

  it("does not round a small share to zero or a large one to 100 %", async () => {
    captureRuns(() =>
      HttpResponse.json({
        evaluated: 100_000,
        changed: 1,
        by_action: { ALLOW: 99_999, REVIEW: 1, BLOCK: 0 },
        precision: 0,
        recall: 1,
      } satisfies RiskBacktestResult),
    );
    const user = await openReadyPage();
    await clickWhenEnabled(user, runButton());
    const result = await findResult();

    expect(figure("Decided differently")).toHaveTextContent("1 (<0.1%)");
    expect(within(result).getByRole("row", { name: "Allow 99,999 >99.9%" })).toBeInTheDocument();
    expect(within(result).getByRole("row", { name: "Block 0 0.0%" })).toBeInTheDocument();
    expect(figure("Precision")).toHaveTextContent(/^0\.0%/);
    expect(figure("Recall")).toHaveTextContent(/^100\.0%/);
  });

  it.each([
    { stopped: 0, reason: "These rules hold or block no payment in this range." },
    { stopped: 4, reason: "None of the payments these rules hold or block has a label." },
  ])("says why precision and recall are missing with $stopped payments held", async ({ stopped, reason }) => {
    captureRuns(() =>
      HttpResponse.json({
        evaluated: 10,
        changed: 0,
        by_action: { ALLOW: 10 - stopped, REVIEW: stopped, BLOCK: 0 },
        precision: null,
        recall: null,
      } satisfies RiskBacktestResult),
    );
    const user = await openReadyPage();
    await clickWhenEnabled(user, runButton());
    await findResult();

    expect(figure("Precision")).toHaveTextContent(/^Not available/);
    expect(figure("Precision")).toHaveTextContent(reason);
    expect(figure("Precision")).not.toHaveTextContent("%");
    expect(figure("Recall")).toHaveTextContent(/^Not available/);
    expect(figure("Recall")).toHaveTextContent("No payment in this range is labelled as fraud.");
    expect(figure("Recall")).not.toHaveTextContent("%");
  });

  it("says that no payments were evaluated instead of dividing by zero", async () => {
    captureRuns(() =>
      HttpResponse.json({
        evaluated: 0,
        changed: 0,
        by_action: { ALLOW: 0, REVIEW: 0, BLOCK: 0 },
        precision: null,
        recall: null,
      } satisfies RiskBacktestResult),
    );
    const user = await openReadyPage();
    await clickWhenEnabled(user, runButton());
    const result = await findResult();

    expect(result).toHaveTextContent("No payments were evaluated in this range");
    expect(result).not.toHaveTextContent(/NaN|%/);
    await expectNoA11yViolations();
  });

  it("marks a result as outdated while the rules or dates differ from its run", async () => {
    captureRuns();
    const user = await openReadyPage();
    await clickWhenEnabled(user, runButton());
    await findResult();
    const mark = /This result belongs to an earlier input/;
    expect(screen.queryByText(mark)).not.toBeInTheDocument();

    setRules(CANDIDATE);
    expect(screen.getByText(mark)).toBeInTheDocument();
    await expectNoA11yViolations();
    setRules(ACTIVE.rules_yaml);
    expect(screen.queryByText(mark)).not.toBeInTheDocument();

    setDay("From", "2026-10-01");
    expect(screen.getByText(mark)).toBeInTheDocument();
    // The result still names the range it was run with.
    expect(screen.getByText("Payments from 2026-09-18 to 2026-10-17 (UTC).")).toBeInTheDocument();

    await clickWhenEnabled(user, runButton());
    expect(await screen.findByText("Payments from 2026-10-01 to 2026-10-17 (UTC).", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.queryByText(mark)).not.toBeInTheDocument();
  });

  it("allows one run at a time and marks an answer to input edited meanwhile", async () => {
    const answer = deferred();
    const sent = captureRuns(async () => {
      await answer.promise;
      return HttpResponse.json(RESULT);
    });
    const user = await openReadyPage();
    await clickWhenEnabled(user, runButton());

    const running = await screen.findByRole("button", { name: "Running…" }, FIND_TIMEOUT);
    expect(running).toBeDisabled();
    setRules(CANDIDATE);
    const form = running.closest("form");
    if (form === null) {
      throw new Error("the form is missing");
    }
    fireEvent.submit(form);
    answer.release();

    await findResult();
    expect(sent).toHaveLength(1);
    expect(screen.getByText(/This result belongs to an earlier input/)).toBeInTheDocument();
  });
});

describe("risk backtest errors", () => {
  it.each([
    { status: 400, code: "invalid_request" },
    { status: 422, code: "validation_failed" },
  ])("shows a $status detail as written and keeps the text", async ({ status, code }) => {
    const detail = "The rules file is not valid:\n  line 3: review must be a number\n  line 4: block is missing";
    captureRuns(() => problem(status, code, detail));
    const user = await openReadyPage();
    const broken = "version: 1\nthresholds:\n  review: many\n";

    setRules(broken);
    await clickWhenEnabled(user, runButton());

    const alert = await screen.findByRole("alert", undefined, FIND_TIMEOUT);
    expect(alert.textContent).toBe(detail);
    expect(alert).toHaveClass("whitespace-pre-wrap");
    expect(rulesField()).toHaveValue(broken);
    expect(screen.queryByRole("region", { name: "Result" })).not.toBeInTheDocument();
    expect(runButton()).toBeEnabled();
  });

  it("lets a pasted file run when the active rules cannot be loaded", async () => {
    server.use(http.get("/v1/risk/rules", () => problem(501, "not_implemented", "Risk rules are not built yet.")));
    const sent = captureRuns();
    const user = await openPage();

    const alert = await screen.findByRole("alert", undefined, FIND_TIMEOUT);
    expect(alert).toHaveTextContent("Risk rules are not built yet.");
    expect(alert).toHaveTextContent("You can still paste a rules file and run it.");
    expect(screen.getByRole("button", { name: "Reset to the active rules" })).toBeDisabled();
    expect(runButton()).toBeDisabled();

    await user.click(rulesField());
    await user.paste(CANDIDATE);
    await clickWhenEnabled(user, runButton());
    await findResult();
    expect(sent[0]?.body).toMatchObject({ rules_yaml: CANDIDATE });
  });

  it("shows both details when neither operation is built", async () => {
    server.use(http.get("/v1/risk/rules", () => problem(501, "not_implemented", "Risk rules are not built yet.")));
    captureRuns(() => problem(501, "not_implemented", "Backtests are not built yet."));
    const user = await openPage();
    await screen.findByText("Risk rules are not built yet.", undefined, FIND_TIMEOUT);

    setRules(CANDIDATE);
    await clickWhenEnabled(user, runButton());

    expect(await screen.findByText("Backtests are not built yet.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getByText("Risk rules are not built yet.")).toBeInTheDocument();
    expect(rulesField()).toHaveValue(CANDIDATE);
    expect(screen.queryByRole("region", { name: "Result" })).not.toBeInTheDocument();
    await expectNoA11yViolations();
  });
});
