import { http, HttpResponse } from "msw";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { toLocalDateTimeInput } from "../../api/clock";
import { problem } from "../../mocks/handlers";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

/** A browser clock 30 days behind the mock API's simulated clock (2026-10-17T14:03:21Z). */
const BROWSER_NOW = new Date("2026-09-17T10:00:00Z");
const API_NOW = new Date("2026-10-17T14:03:21Z");

afterEach(() => {
  vi.useRealTimers();
});

async function renderBalances() {
  renderApp("/balances");
  await signIn();
  await screen.findByRole("heading", { name: "Balances" }, FIND_TIMEOUT);
}

describe("balances page", () => {
  it("renders pending, posted and available per currency", async () => {
    await renderBalances();

    const cad = await screen.findByRole("row", { name: /CAD/ }, FIND_TIMEOUT);
    expect(within(cad).getByText("$1,425.00")).toBeInTheDocument();
    expect(within(cad).getAllByText("$1,250.00")).toHaveLength(2);

    const usd = screen.getByRole("row", { name: /USD/ });
    expect(within(usd).getAllByText("US$71.32")).toHaveLength(3);
  });

  it("defaults the as-of picker to the API clock in demo mode, not the browser clock", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(BROWSER_NOW);
    const captured: (string | null)[] = [];
    server.use(
      http.get("/v1/balances", ({ request }) => {
        const asOf = new URL(request.url).searchParams.get("as_of");
        captured.push(asOf);
        return HttpResponse.json({
          as_of: asOf ?? API_NOW.toISOString(),
          data: [{ currency: "CAD", pending_minor: 142500, posted_minor: 125000, available_minor: 125000 }],
        });
      }),
    );

    await renderBalances();

    const input = screen.getByLabelText("As of");
    await waitFor(() => expect(input).toHaveValue(toLocalDateTimeInput(API_NOW, { seconds: true })), FIND_TIMEOUT);
    expect(input).not.toHaveValue(toLocalDateTimeInput(BROWSER_NOW, { seconds: true }));
    // The default is a display of the API's answer: until the merchant picks an instant the page
    // keeps asking for current balances, so no `as_of` was sent.
    expect(captured).toEqual([null]);
  });

  it("refetches with an RFC 3339 UTC as_of and clears back to current", async () => {
    const captured: (string | null)[] = [];
    const historical = (asOf: string) => ({
      as_of: asOf,
      data: [{ currency: "CAD", pending_minor: 100000, posted_minor: 100000, available_minor: 100000 }],
    });
    const current = {
      as_of: "2026-10-17T14:03:21Z",
      data: [{ currency: "CAD", pending_minor: 142500, posted_minor: 125000, available_minor: 125000 }],
    };
    server.use(
      http.get("/v1/balances", ({ request }) => {
        const asOf = new URL(request.url).searchParams.get("as_of");
        captured.push(asOf);
        // The picker's default is the API's current instant, which is the same as "current".
        return HttpResponse.json(asOf === null || Date.parse(asOf) >= Date.parse(current.as_of) ? current : historical(asOf));
      }),
    );

    await renderBalances();
    expect(await screen.findByText("$1,425.00", undefined, FIND_TIMEOUT)).toBeInTheDocument();

    const expectedInstant = new Date("2026-10-16T00:00").toISOString();
    fireEvent.change(screen.getByLabelText("As of"), { target: { value: "2026-10-16T00:00" } });

    expect(await screen.findAllByText("$1,000.00", undefined, FIND_TIMEOUT)).toHaveLength(3);
    expect(captured.at(-1)).toBe(expectedInstant);
    expect(screen.getByText(expectedInstant)).toBeInTheDocument();

    await setupUser().click(screen.getByRole("button", { name: "Clear" }));
    expect(await screen.findByText("$1,425.00", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(captured.at(-1)).toBeNull();
    expect(screen.getByLabelText("As of")).toHaveValue("");
  });

  it("renders JPY without decimals", async () => {
    server.use(
      http.get("/v1/balances", () =>
        HttpResponse.json({
          as_of: "2026-10-17T14:03:21Z",
          data: [{ currency: "JPY", pending_minor: 88000, posted_minor: 88000, available_minor: 88000 }],
        }),
      ),
    );

    await renderBalances();

    const jpy = await screen.findByRole("row", { name: /JPY/ }, FIND_TIMEOUT);
    expect(within(jpy).getAllByText("JP¥88,000")).toHaveLength(3);
    expect(within(jpy).queryByText(/88,000\./)).not.toBeInTheDocument();
  });

  it("shows the problem detail when the balances cannot be loaded", async () => {
    server.use(
      http.get("/v1/balances", () =>
        HttpResponse.json(problem(400, "invalid_request", "as_of must be an RFC 3339 instant."), { status: 400 }),
      ),
    );

    await renderBalances();

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "as_of must be an RFC 3339 instant.",
    );
  });
});
