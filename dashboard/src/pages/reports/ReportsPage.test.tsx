import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import type { components } from "../../api/schema";
import { problem } from "../../mocks/handlers";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { expectNoA11yViolations } from "../../test/axe";
import { FIND_TIMEOUT, setupUser } from "../../test/user";
import { DELAY_REFRESH_MS, DelayBadge, formatDelay, UP_TO_DATE_LIMIT_MS } from "./DelayBadge";

type Row = components["schemas"]["DailySummaryRow"];
type ReadModelStatus = components["schemas"]["ReadModelStatus"];

/** A browser clock 30 days behind the mock API's simulated clock (2026-10-17T14:03:21Z). */
const BROWSER_NOW = new Date("2026-09-17T10:00:00Z");

function row(date: string, currency: Row["currency"], gross: number, fees = 0, refunds = 0): Row {
  return {
    date,
    currency,
    gross_minor: gross,
    fees_minor: fees,
    refunds_minor: refunds,
    net_minor: gross - fees - refunds,
    payments_count: gross === 0 ? 0 : 2,
    refunds_count: refunds === 0 ? 0 : 1,
  };
}

let sent: URLSearchParams[] = [];

beforeEach(() => {
  sent = [];
});

afterEach(() => {
  vi.useRealTimers();
});

function answerWith(rows: Row[]): void {
  server.use(
    http.get("/v1/reports/daily_summary", ({ request }) => {
      sent.push(new URL(request.url).searchParams);
      return HttpResponse.json({ data: rows });
    }),
  );
}

function statusIs(status: ReadModelStatus): void {
  server.use(http.get("/v1/read_models/status", () => HttpResponse.json(status)));
}

function notImplemented() {
  return HttpResponse.json(problem(501, "not_implemented", "Read models are not available."), { status: 501 });
}

async function openReports(): Promise<void> {
  renderApp("/reports");
  await signIn();
  await screen.findByRole("heading", { name: "Reports" }, FIND_TIMEOUT);
}

function block(currency: string): Promise<HTMLElement> {
  return screen.findByRole("region", { name: currency }, FIND_TIMEOUT);
}

/** The totals of a currency block as `{ Gross: "$1.00", … }`. */
function totalsOf(region: HTMLElement): Record<string, string> {
  const terms = [...region.querySelectorAll("dt")];
  return Object.fromEntries(terms.map((term) => [term.textContent, term.nextElementSibling?.textContent ?? ""]));
}

function bar(region: HTMLElement, day: string): SVGPathElement {
  const found = region.querySelector<SVGPathElement>(`path[data-day="${day}"]`);
  if (found === null) {
    throw new Error(`no bar for ${day}`);
  }
  return found;
}

/** Where a bar starts (`M x,y`: its left edge on the zero line) and where it ends (`Q x,y`: its value). */
function barGeometry(region: HTMLElement, day: string): { x: number; start: number; end: number } {
  const match = /^M([\d.]+),([\d.]+) V[\d.]+ Q[\d.]+,([\d.]+)/.exec(bar(region, day).getAttribute("d") ?? "");
  return { x: Number(match?.[1]), start: Number(match?.[2]), end: Number(match?.[3]) };
}

describe("reports page", () => {
  it("shows totals, a chart and every row of the contract's example", async () => {
    await openReports();

    const cad = await block("CAD");
    expect(totalsOf(cad)).toEqual({
      Gross: "$12,500.00",
      Fees: "$387.50",
      Refunded: "$250.00",
      Net: "$11,862.50",
      Payments: "84",
      Refunds: "3",
    });
    expect(within(cad).getByRole("img", { name: "Net per day in CAD" })).toHaveAccessibleDescription(
      /\$11,862\.50 on 2026-10-17/,
    );
    const cells = within(within(cad).getByRole("row", { name: /2026-10-17/ })).getAllByRole("cell");
    expect(cells.map((cell) => cell.textContent)).toEqual(["$12,500.00", "$387.50", "$250.00", "$11,862.50", "84", "3"]);
  });

  it("asks for the last 30 days by the API clock, not the browser clock", async () => {
    vi.useFakeTimers({ toFake: ["Date"], now: BROWSER_NOW });
    answerWith([row("2026-10-17", "CAD", 1000)]);
    await openReports();
    await block("CAD");

    expect(sent.map(String)).toEqual(["from=2026-09-18&to=2026-10-17"]);
    expect(screen.getByLabelText("From (UTC)")).toHaveValue("2026-09-18");
    expect(screen.getByLabelText("To (UTC)")).toHaveValue("2026-10-17");
  });

  it("sends the chosen range and currency", async () => {
    answerWith([row("2026-10-02", "JPY", 88_000)]);
    await openReports();
    const user = setupUser();
    await block("JPY");

    fireEvent.change(screen.getByLabelText("From (UTC)"), { target: { value: "2026-10-01" } });
    fireEvent.change(screen.getByLabelText("To (UTC)"), { target: { value: "2026-10-03" } });
    await user.selectOptions(screen.getByLabelText("Currency"), "JPY");
    expect(sent).toHaveLength(1);
    await user.click(screen.getByRole("button", { name: "Show report" }));

    expect(await screen.findByText("Showing 2026-10-01 to 2026-10-03.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(sent.slice(1).map(String)).toEqual(["from=2026-10-01&to=2026-10-03&currency=JPY"]);
  });

  it("asks again when the same report is requested twice", async () => {
    answerWith([row("2026-10-17", "CAD", 1000)]);
    await openReports();
    await block("CAD");

    answerWith([row("2026-10-17", "CAD", 2500)]);
    await setupUser().click(screen.getByRole("button", { name: "Show report" }));

    await waitFor(async () => expect(totalsOf(await block("CAD")).Gross).toBe("$25.00"), FIND_TIMEOUT);
  });

  it("refuses an empty and a reversed range without sending it", async () => {
    answerWith([row("2026-10-17", "CAD", 1000)]);
    await openReports();
    const user = setupUser();
    await block("CAD");
    const from = screen.getByLabelText("From (UTC)");

    fireEvent.change(from, { target: { value: "" } });
    await user.click(screen.getByRole("button", { name: "Show report" }));
    expect(screen.getByRole("alert")).toHaveTextContent("Enter a from date and a to date.");
    expect(from).toBeInvalid();

    fireEvent.change(from, { target: { value: "2026-10-18" } });
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Show report" }));
    expect(screen.getByRole("alert")).toHaveTextContent("The from date must not be after the to date.");
    expect(from).toHaveAccessibleDescription("The from date must not be after the to date.");
    await expectNoA11yViolations();

    expect(sent).toHaveLength(1);
  });

  it("keeps the totals of each currency apart and exact", async () => {
    answerWith([
      row("2026-10-15", "JPY", 88_000, 2_640),
      row("2026-10-15", "CAD", 300_000_000_000_001, 1),
      row("2026-10-16", "CAD", 300_000_000_000_001, 1, 1),
      row("2026-10-17", "CAD", 300_000_000_000_001, 1),
      row("2026-10-17", "EUR", 1_000, 30),
    ]);
    await openReports();

    const cad = await block("CAD");
    expect(totalsOf(cad)).toEqual({
      Gross: "$9,000,000,000,000.03",
      Fees: "$0.03",
      Refunded: "$0.01",
      Net: "$8,999,999,999,999.99",
      Payments: "6",
      Refunds: "1",
    });
    expect(totalsOf(await block("EUR"))).toMatchObject({ Gross: "€10.00", Net: "€9.70" });
    expect(totalsOf(await block("JPY"))).toMatchObject({ Gross: "JP¥88,000", Fees: "JP¥2,640", Net: "JP¥85,360" });
    expect(screen.getAllByRole("img")).toHaveLength(3);
    expect(within(cad).getAllByRole("row")).toHaveLength(4);
    await expectNoA11yViolations();
  });

  it("draws a negative net below the zero line and leaves missing days empty", async () => {
    answerWith([
      row("2026-10-11", "CAD", 10_000),
      row("2026-10-12", "CAD", 0, 0, 5_000),
      row("2026-10-17", "CAD", 20_000),
    ]);
    await openReports();
    const user = setupUser();
    await block("CAD");
    fireEvent.change(screen.getByLabelText("From (UTC)"), { target: { value: "2026-10-11" } });
    await user.click(screen.getByRole("button", { name: "Show report" }));
    await screen.findByText("Showing 2026-10-11 to 2026-10-17.", undefined, FIND_TIMEOUT);

    const cad = await block("CAD");
    const first = barGeometry(cad, "2026-10-11");
    const negative = barGeometry(cad, "2026-10-12");
    const last = barGeometry(cad, "2026-10-17");
    const zero = Number(cad.querySelector("[data-zero-line]")?.getAttribute("y1"));

    // Every bar starts on the zero line; a smaller y is higher on the screen.
    expect([first.start, negative.start, last.start]).toEqual([zero, zero, zero]);
    expect(first.end).toBeLessThan(zero);
    expect(negative.end).toBeGreaterThan(zero);
    expect(zero - last.end).toBeCloseTo(2 * (zero - first.end));
    expect(negative.end - zero).toBeCloseTo((zero - first.end) / 2);

    // 17 October is six days after 11 October, although only one other row lies between them.
    expect(last.x - first.x).toBeCloseTo(6 * (negative.x - first.x));
    expect(cad.querySelectorAll("path[data-day]")).toHaveLength(3);
    expect(totalsOf(cad).Net).toBe("$250.00");
    expect(within(cad).getByRole("row", { name: /2026-10-12/ })).toHaveTextContent("-$50.00");
    expect(within(cad).queryByRole("row", { name: /2026-10-13/ })).not.toBeInTheDocument();
  });

  it("shows the values of the day under the pointer, and says when a day had none", async () => {
    answerWith([row("2026-10-17", "CAD", 10_000)]);
    await openReports();
    const cad = await block("CAD");
    const chart = within(cad).getByRole("img");

    // jsdom has no layout: the chart starts at 0 and has its default width.
    fireEvent.pointerMove(chart, { clientX: 620 });
    expect(within(cad).getByText(/2026-10-17 · Net/)).toHaveTextContent(
      "2026-10-17 · Net $100.00 · 2 payments · 0 refunds",
    );
    fireEvent.pointerMove(chart, { clientX: 0 });
    expect(within(cad).getByText("2026-09-18 · No payments or refunds")).toBeInTheDocument();
    fireEvent.pointerLeave(chart);
    expect(within(cad).getByText("Point at a day to see its values.")).toBeInTheDocument();
  });

  it("says so when the range has no payments or refunds", async () => {
    answerWith([]);
    await openReports();

    expect(
      await screen.findByText("No payments or refunds from 2026-09-18 to 2026-10-17.", undefined, FIND_TIMEOUT),
    ).toHaveAttribute("role", "status");
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    expect(screen.queryByRole("img")).not.toBeInTheDocument();
    await expectNoA11yViolations();
  });

  it("shows the problem detail when the report is not available", async () => {
    server.use(
      http.get("/v1/reports/daily_summary", () =>
        HttpResponse.json(problem(501, "not_implemented", "The daily summary is not available yet."), { status: 501 }),
      ),
    );
    await openReports();

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "The daily summary is not available yet.",
    );
    expect(screen.queryByText(/No payments or refunds/)).not.toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Show report" })).toBeEnabled();
    await expectNoA11yViolations();
  });
});

describe("delay badge", () => {
  it("says the data is up to date when the delay is very small", async () => {
    await openReports();

    expect(await screen.findByText("Up to date", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    await block("CAD");
    await expectNoA11yViolations();
  });

  it("shows the largest delay of all consumers, with another icon than up to date", async () => {
    statusIs({ enabled: true, consumers: [{ consumer: "payments_list", lag_ms: UP_TO_DATE_LIMIT_MS }] });
    await openReports();
    const current = await screen.findByText("Up to date", undefined, FIND_TIMEOUT);
    const currentIcon = current.querySelector("svg")?.innerHTML;

    statusIs({
      enabled: true,
      consumers: [
        { consumer: "payments_list", lag_ms: 240 },
        { consumer: "daily_summary", lag_ms: 12_300 },
        { consumer: "other", lag_ms: 6_000 },
      ],
    });
    // Opening the page again reads the delay again.
    const user = setupUser();
    await user.click(screen.getByRole("link", { name: "Balances" }));
    await screen.findByRole("heading", { name: "Balances" }, FIND_TIMEOUT);
    await user.click(screen.getByRole("link", { name: "Reports" }));

    const late = await screen.findByText("Data is about 12 s behind", undefined, FIND_TIMEOUT);
    expect(late.querySelector("svg")?.innerHTML).not.toBe(currentIcon);
    await block("CAD");
    await expectNoA11yViolations();
  });

  it("refreshes while the page is open, and disappears when the delay is no longer known", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    statusIs({ enabled: true, consumers: [{ consumer: "daily_summary", lag_ms: 0 }] });
    await openReports();
    await screen.findByText("Up to date", undefined, FIND_TIMEOUT);

    statusIs({ enabled: true, consumers: [{ consumer: "daily_summary", lag_ms: 180_000 }] });
    await vi.advanceTimersByTimeAsync(DELAY_REFRESH_MS);
    await screen.findByText("Data is about 3 min behind", undefined, FIND_TIMEOUT);

    server.use(http.get("/v1/read_models/status", () => HttpResponse.error()));
    await vi.advanceTimersByTimeAsync(DELAY_REFRESH_MS);
    await waitFor(() => expect(screen.queryByText(/behind|Up to date/)).not.toBeInTheDocument(), FIND_TIMEOUT);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("leaves the report alone when the status is not available", async () => {
    server.use(http.get("/v1/read_models/status", () => notImplemented()));
    await openReports();

    expect(totalsOf(await block("CAD")).Gross).toBe("$12,500.00");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it.each([
    ["the read models are off", () => HttpResponse.json({ enabled: false, consumers: [] })],
    ["no consumer reports a delay", () => HttpResponse.json({ enabled: true, consumers: [] })],
    ["the status is not available", notImplemented],
    ["the request fails", () => HttpResponse.error()],
  ])("shows nothing when %s", async (_name, answer) => {
    server.use(http.get("/v1/read_models/status", () => answer()));
    // On its own, so the test can wait until the answer has been handled before it looks.
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const { container } = render(
      <QueryClientProvider client={queryClient}>
        <DelayBadge />
      </QueryClientProvider>,
    );

    await waitFor(() => {
      const state = queryClient.getQueryState(["read-model-status"]);
      expect((state?.dataUpdateCount ?? 0) + (state?.errorUpdateCount ?? 0)).toBe(1);
    }, FIND_TIMEOUT);
    expect(container).toBeEmptyDOMElement();
  });

  it("writes delays in readable units", () => {
    expect([5_400, 59_400, 59_600, 180_000, 3_590_000, 18_000_000, 259_200_000].map(formatDelay)).toEqual([
      "5 s",
      "59 s",
      "1 min",
      "3 min",
      "1 h",
      "5 h",
      "3 days",
    ]);
  });
});
