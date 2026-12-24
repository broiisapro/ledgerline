import { http, HttpResponse } from "msw";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { toLocalDateTimeInput } from "../../api/clock";
import { MoneyRequestStatusValues } from "../../api/enums.generated";
import type { components } from "../../api/schema";
import { problem } from "../../mocks/handlers";
import { specExamples } from "../../mocks/handlers.generated";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { expectNoA11yViolations } from "../../test/axe";
import { clickWhenEnabled, FIND_TIMEOUT, setupUser } from "../../test/user";

type MoneyRequest = components["schemas"]["MoneyRequest"];

const EXAMPLE = specExamples.createMoneyRequest as MoneyRequest;
const OTHER_ID = "mr_7zq8w5z1t7v9x2c4b6n8m0p3rd";

/** The mock API's clock is 2026-10-17T14:03:21Z; the browser is a month behind it. */
const BROWSER_NOW = new Date("2026-09-17T10:00:00Z");
const DEFAULT_EXPIRY = new Date("2026-10-24T14:03:00Z");

afterEach(() => {
  vi.useRealTimers();
});

async function renderList() {
  renderApp("/money-requests");
  await signIn();
  await screen.findByRole("heading", { name: "Money requests" }, FIND_TIMEOUT);
}

async function openForm(user: ReturnType<typeof setupUser>) {
  await user.click(screen.getByRole("button", { name: "New request" }));
  const dialog = await screen.findByRole("dialog", { name: "New money request" }, FIND_TIMEOUT);
  await waitFor(() => expect(within(dialog).getByLabelText(/^Expires/)).not.toHaveValue(""), FIND_TIMEOUT);
  return dialog;
}

/** Records every create call and answers it with the contract's example. */
function captureCreates() {
  const calls: { body: unknown; csrf: string | null; key: string | null }[] = [];
  server.use(
    http.post("/v1/money_requests", async ({ request }) => {
      calls.push({
        body: await request.json(),
        csrf: request.headers.get("X-CSRF-Token"),
        key: request.headers.get("Idempotency-Key"),
      });
      return HttpResponse.json({ ...EXAMPLE, amount_minor: 2510 }, { status: 201 });
    }),
  );
  return calls;
}

describe("money requests list", () => {
  it("shows a request with its status, payer, amount, memo, expiry and a link", async () => {
    await renderList();

    const row = await screen.findByRole("row", { name: new RegExp(EXAMPLE.id) }, FIND_TIMEOUT);
    expect(within(row).getByText("accepted")).toBeInTheDocument();
    expect(within(row).getByText("payer@example.test")).toBeInTheDocument();
    expect(within(row).getByText("$25.00")).toBeInTheDocument();
    expect(within(row).getByText("Invoice 1042")).toBeInTheDocument();
    expect(row.querySelector("time")).toHaveAttribute("datetime", "2026-10-24T14:00:00Z");
    expect(within(row).getByRole("link", { name: EXAMPLE.id })).toHaveAttribute("href", `/money-requests/${EXAMPLE.id}`);
    expect(screen.getByRole("link", { name: "Money requests" })).toHaveAttribute("href", "/money-requests");
    await expectNoA11yViolations();
  });

  it("filters by every status of the contract and starts again at the first page", async () => {
    const queries: string[] = [];
    server.use(
      http.get("/v1/money_requests", ({ request }) => {
        const params = new URL(request.url).searchParams;
        queries.push(`${params.get("status") ?? "all"}/${params.get("cursor") ?? "first"}`);
        const second = params.get("cursor") === "cur_second";
        const data = params.has("status") ? [] : [{ ...EXAMPLE, id: second ? OTHER_ID : EXAMPLE.id }];
        return HttpResponse.json({ data, next_cursor: params.has("status") || second ? null : "cur_second" });
      }),
    );
    await renderList();
    const user = setupUser();
    await screen.findByRole("row", { name: new RegExp(EXAMPLE.id) }, FIND_TIMEOUT);

    await clickWhenEnabled(user, screen.getByRole("button", { name: "Next" }));
    await screen.findByRole("row", { name: new RegExp(OTHER_ID) }, FIND_TIMEOUT);
    expect(screen.getByText("Page 2")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Next" })).toBeDisabled();

    const filter = screen.getByLabelText("Status");
    expect(within(filter).getAllByRole("option").map((option) => option.textContent)).toEqual([
      "All",
      ...MoneyRequestStatusValues,
    ]);
    await user.selectOptions(filter, "declined");

    expect(await screen.findByText("No money requests have this status.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getByText("Page 1")).toBeInTheDocument();
    expect(queries).toEqual(["all/first", "all/cur_second", "declined/first"]);
  });

  it("shows the detail of a 501 and neither an empty table nor a count", async () => {
    server.use(
      http.get("/v1/money_requests", () =>
        HttpResponse.json(problem(501, "not_implemented", "GET /v1/money_requests is not implemented yet."), { status: 501 }),
      ),
    );
    await renderList();

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "GET /v1/money_requests is not implemented yet.",
    );
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    expect(screen.queryByText(/No money requests|on this page/)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Next" })).toBeDisabled();
    await expectNoA11yViolations();
  });
});

describe("new money request", () => {
  it("sends a typed 25.10 as exactly 2510 cents with the default expiry", async () => {
    const calls = captureCreates();
    await renderList();
    const user = setupUser();
    const dialog = await openForm(user);

    await user.type(within(dialog).getByLabelText("Payer"), " payer@example.test ");
    await user.type(within(dialog).getByLabelText("Amount"), "25.10");
    await user.type(within(dialog).getByLabelText(/^Memo/), "Invoice 1042");
    expect(within(within(dialog).getByLabelText("Currency")).getAllByRole("option")).toHaveLength(1);
    await user.click(within(dialog).getByRole("button", { name: "Send request" }));

    expect(await screen.findByText(/Asked payer@example\.test for \$25\.10/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "View the request" })).toHaveAttribute("href", `/money-requests/${EXAMPLE.id}`);
    expect(calls).toEqual([
      {
        body: {
          payer_handle: "payer@example.test",
          amount_minor: 2510,
          currency: "CAD",
          memo: "Invoice 1042",
          expires_at: DEFAULT_EXPIRY.toISOString(),
        },
        csrf: "csrf_mock_9y2m4vq7xk1p",
        key: expect.stringMatching(/^ik_/) as string,
      },
    ]);
  });

  it("refuses 25.105, an empty payer and a memo of 141 characters without sending anything", async () => {
    const calls = captureCreates();
    await renderList();
    const user = setupUser();
    const dialog = await openForm(user);

    await user.type(within(dialog).getByLabelText("Amount"), "25.105");
    fireEvent.change(within(dialog).getByLabelText(/^Memo/), { target: { value: "x".repeat(141) } });
    await user.click(within(dialog).getByRole("button", { name: "Send request" }));

    expect(within(dialog).getByText("CAD has at most 2 decimals.")).toBeInTheDocument();
    expect(within(dialog).getByText("Enter the payer, for example an email address.")).toBeInTheDocument();
    expect(within(dialog).getByText("The memo can have at most 140 characters.")).toBeInTheDocument();
    expect(within(dialog).getByLabelText("Amount")).toBeInvalid();
    await expectNoA11yViolations();

    // Once the fields are right the same form goes out, with 140 characters counted as people do.
    fireEvent.change(within(dialog).getByLabelText("Amount"), { target: { value: "25.1" } });
    fireEvent.change(within(dialog).getByLabelText(/^Memo/), { target: { value: "🍁".repeat(140) } });
    await user.type(within(dialog).getByLabelText("Payer"), "payer@example.test");
    await user.click(within(dialog).getByRole("button", { name: "Send request" }));

    await screen.findByText(/^Asked payer@example\.test/, undefined, FIND_TIMEOUT);
    expect(calls).toHaveLength(1);
    expect(calls[0]?.body).toMatchObject({ amount_minor: 2510, memo: "🍁".repeat(140) });
  });

  it("takes the default expiry from the API's clock and refuses one that has passed there", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(BROWSER_NOW);
    const calls = captureCreates();
    await renderList();
    const user = setupUser();
    const dialog = await openForm(user);

    const expiry = within(dialog).getByLabelText(/^Expires/);
    expect(expiry).toHaveValue(toLocalDateTimeInput(DEFAULT_EXPIRY));

    await user.type(within(dialog).getByLabelText("Payer"), "payer@example.test");
    await user.type(within(dialog).getByLabelText("Amount"), "25.10");
    // Weeks ahead for the browser, but 21 seconds ago for the API.
    fireEvent.change(expiry, { target: { value: toLocalDateTimeInput(new Date("2026-10-17T14:03:00Z")) } });
    await user.click(within(dialog).getByRole("button", { name: "Send request" }));
    expect(within(dialog).getByRole("alert")).toHaveTextContent("The expiry must be later than the API's current time.");
    expect(calls).toHaveLength(0);

    fireEvent.change(expiry, { target: { value: toLocalDateTimeInput(new Date("2026-10-17T14:04:00Z")) } });
    await user.click(within(dialog).getByRole("button", { name: "Send request" }));
    await screen.findByText(/^Asked payer@example\.test/, undefined, FIND_TIMEOUT);
    expect(calls[0]?.body).toEqual({
      payer_handle: "payer@example.test",
      amount_minor: 2510,
      currency: "CAD",
      expires_at: "2026-10-17T14:04:00.000Z",
    });
  });

  it("reads the API's clock again when the form opens", async () => {
    let asOf = "2026-10-17T14:03:21Z";
    server.use(
      http.get("/v1/balances", () =>
        HttpResponse.json({ ...(specExamples.getMerchantBalances as Record<string, unknown>), as_of: asOf }),
      ),
    );
    await renderList();
    const user = setupUser();
    await openForm(user);
    await user.click(screen.getByRole("button", { name: "Cancel" }));

    asOf = "2026-11-01T09:30:00Z";
    const dialog = await openForm(user);
    await waitFor(
      () =>
        expect(within(dialog).getByLabelText(/^Expires/)).toHaveValue(
          toLocalDateTimeInput(new Date("2026-11-08T09:30:00Z")),
        ),
      FIND_TIMEOUT,
    );
  });

  it("leaves the expiry empty and sends nothing while the API's clock is unknown", async () => {
    let answer: () => void = () => undefined;
    const blocked = new Promise<void>((resolve) => {
      answer = resolve;
    });
    server.use(
      http.get("/v1/balances", async () => {
        await blocked;
        return HttpResponse.json(specExamples.getMerchantBalances as Record<string, unknown>);
      }),
    );
    await renderList();
    const user = setupUser();
    await user.click(screen.getByRole("button", { name: "New request" }));

    expect(screen.getByLabelText(/^Expires/)).toHaveValue("");
    expect(screen.getByText("Reading the API clock…")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Send request" })).toBeDisabled();

    answer();
    await waitFor(() => expect(screen.getByLabelText(/^Expires/)).not.toHaveValue(""), FIND_TIMEOUT);
    expect(screen.getByRole("button", { name: "Send request" })).toBeEnabled();
  });

  it("shows a refusal by the API and starts clean when it is opened again", async () => {
    server.use(
      http.post("/v1/money_requests", () =>
        HttpResponse.json(problem(422, "invalid_request", "payer_handle has a character that isn't allowed"), { status: 422 }),
      ),
    );
    await renderList();
    const user = setupUser();
    const dialog = await openForm(user);
    await user.type(within(dialog).getByLabelText("Payer"), "payer@example.test");
    await user.type(within(dialog).getByLabelText("Amount"), "25.10");
    await user.click(within(dialog).getByRole("button", { name: "Send request" }));
    expect(await within(dialog).findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "payer_handle has a character that isn't allowed",
    );

    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    const reopened = await openForm(user);
    expect(within(reopened).queryByRole("alert")).not.toBeInTheDocument();
    expect(within(reopened).getByLabelText("Payer")).toHaveValue("");
    expect(within(reopened).getByLabelText("Amount")).toHaveValue("");
  });

  it("keeps the idempotency key after a lost answer until the request is really answered", async () => {
    const keys: (string | null)[] = [];
    server.use(
      http.post("/v1/money_requests", ({ request }) => {
        keys.push(request.headers.get("Idempotency-Key"));
        switch (keys.length) {
          case 1:
            return HttpResponse.error();
          // The first request is still running on the server, so it may yet ask the payer.
          case 2:
            return HttpResponse.json(problem(409, "idempotency_request_in_progress", "This request is still being processed."), { status: 409 });
          default:
            return HttpResponse.json(EXAMPLE, { status: 201 });
        }
      }),
    );
    await renderList();
    const user = setupUser();
    const dialog = await openForm(user);
    await user.type(within(dialog).getByLabelText("Payer"), "payer@example.test");
    await user.type(within(dialog).getByLabelText("Amount"), "25");
    await user.click(within(dialog).getByRole("button", { name: "Send request" }));
    await within(dialog).findByRole("alert", undefined, FIND_TIMEOUT);
    await clickWhenEnabled(user, within(dialog).getByRole("button", { name: "Send request" }));
    await within(dialog).findByText("This request is still being processed.", undefined, FIND_TIMEOUT);
    await clickWhenEnabled(user, within(dialog).getByRole("button", { name: "Send request" }));

    await screen.findByText(/^Asked payer@example\.test/, undefined, FIND_TIMEOUT);
    expect(keys).toHaveLength(3);
    expect(keys[0]).not.toBeNull();
    expect(new Set(keys).size).toBe(1);
  });
});
