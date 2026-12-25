import { http, HttpResponse } from "msw";
import { screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { endOfUtcDay, toLocalDateTimeInput } from "../../api/clock";
import { FOOTER_TEXT } from "../../components/AppLayout";
import type { PaymentIntent } from "../../mocks/handlers";
import { specExamples } from "../../mocks/handlers.generated";
import { server } from "../../mocks/node";
import { navItems, pages } from "../../router/pages";
import { renderApp, signIn } from "../../test/app";
import { FIND_TIMEOUT, clickWhenEnabled, setupUser } from "../../test/user";

/** A browser clock 30 days behind the mock API's simulated clock (2026-10-17T14:03:21Z). */
const BROWSER_NOW = new Date("2026-09-17T10:00:00Z");
const API_NOW = new Date("2026-10-17T14:03:21Z");

afterEach(() => {
  vi.useRealTimers();
});

describe("AppLayout and routing", () => {
  it("registers every page through the route glob", () => {
    expect(pages.length).toBeGreaterThanOrEqual(10);
    expect(navItems.map((item) => item.label)).toEqual([
      "Payments",
      "Balances",
      "Ledger explorer",
      "Payouts",
      "Money requests",
      "Webhooks",
      "API keys",
      "Reconciliation",
      "Risk backtest",
      "Reports",
      "Simulator",
    ]);
  });

  it("shows the login screen and the simulation footer when signed out", async () => {
    renderApp("/payments");

    expect(await screen.findByRole("heading", { name: "Sign in to Ledgerline" }, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getByText(FOOTER_TEXT)).toBeInTheDocument();
    expect(screen.queryByRole("navigation", { name: "Sections" })).not.toBeInTheDocument();
  });

  it("rejects a wrong password with the documented problem detail", async () => {
    renderApp("/payments");
    const user = setupUser();

    await user.type(await screen.findByLabelText("Email", undefined, FIND_TIMEOUT), "demo@ledgerline.test");
    await user.type(screen.getByLabelText("Password"), "wrong-password");
    await user.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent("Email or password is incorrect.");
  });

  it("redirects the root route and navigates to a placeholder page", async () => {
    renderApp("/");
    await signIn();

    const nav = screen.getByRole("navigation", { name: "Sections" });
    for (const item of navItems) {
      expect(within(nav).getByRole("link", { name: item.label })).toBeInTheDocument();
    }

    await setupUser().click(within(nav).getByRole("link", { name: "Ledger explorer" }));
    expect(await screen.findByRole("heading", { name: "Ledger explorer" }, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getByText(FOOTER_TEXT)).toBeInTheDocument();
  });
});

describe("payments list", () => {
  it("signs in through the mocked cookie flow and renders the first page of intents", async () => {
    renderApp("/payments");
    await signIn();

    const row = await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT);
    expect(within(row).getByText("$100.00")).toBeInTheDocument();
    expect(within(row).getByText("succeeded")).toBeInTheDocument();
    expect(screen.getByText("Page 1")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Previous" })).toBeDisabled();
  });

  it("pages through next_cursor and renders JPY without decimals", async () => {
    renderApp("/payments");
    await signIn();
    const user = setupUser();

    await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT);
    await clickWhenEnabled(user, screen.getByRole("button", { name: "Next" }));

    const jpyRow = await screen.findByRole("row", { name: /pi_x5ey3x2r1vxpf1drv6v6aftnx4/ }, FIND_TIMEOUT);
    expect(within(jpyRow).getByText(/88,000/)).toBeInTheDocument();
    expect(within(jpyRow).queryByText(/88,000\./)).not.toBeInTheDocument();
    expect(screen.queryByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ })).not.toBeInTheDocument();
    expect(screen.getByText("Page 2")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Next" })).toBeDisabled();

    await clickWhenEnabled(user, screen.getByRole("button", { name: "Previous" }));
    expect(await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getByText("Page 1")).toBeInTheDocument();
  });

  /**
   * Regression test. The default created-to is the end of the API's simulated business day,
   * which arrives after the session does. The list used to fetch its first page once before that
   * default was known and again once it arrived; `keepPreviousData` kept the first answer on
   * screen while the second request was in flight, so the pager was disabled at the very moment a
   * test could see rows. A click that landed in that window did nothing (user-event ignores a
   * disabled button), and the next page never came. One request per page, with final filters.
   */
  it("loads the first page once the API clock has fixed the created-to default", async () => {
    const listRequests: string[] = [];
    const listener = ({ request }: { request: Request }): void => {
      const url = new URL(request.url);
      if (url.pathname === "/v1/payment_intents") {
        listRequests.push(url.search);
      }
    };
    server.events.on("request:start", listener);
    try {
      renderApp("/payments");
      await signIn();

      await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT);
    } finally {
      server.events.removeListener("request:start", listener);
    }

    expect(listRequests).toHaveLength(1);
    expect(new URLSearchParams(listRequests[0]).get("created_to")).toBe(endOfUtcDay(API_NOW).toISOString());
  });

  it("links each row to the payment detail timeline", async () => {
    renderApp("/payments");
    await signIn();
    const user = setupUser();

    const row = await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT);
    await user.click(within(row).getByRole("link", { name: "pi_12cn5n7129d5cck25fqxdzjrzw" }));

    expect(
      await screen.findByRole("heading", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT),
    ).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Timeline" })).toBeInTheDocument();
  });

  it("filters by status and currency through the contract's query parameters", async () => {
    renderApp("/payments");
    await signIn();
    const user = setupUser();

    await screen.findByRole("row", { name: /pi_gqjynq1k05j6qnnren7z29yr4b/ }, FIND_TIMEOUT);

    await user.selectOptions(screen.getByLabelText("Status"), "succeeded");
    await waitFor(() => {
      expect(screen.queryByRole("row", { name: /pi_gqjynq1k05j6qnnren7z29yr4b/ })).not.toBeInTheDocument();
    }, FIND_TIMEOUT);
    expect(screen.getByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ })).toBeInTheDocument();
    expect(screen.getByText("Page 1")).toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText("Currency"), "CAD");
    expect(screen.getByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ })).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.queryByRole("row", { name: /pi_tk70ze99cwj132w1jws193rpye/ })).not.toBeInTheDocument();
    }, FIND_TIMEOUT);

    await user.selectOptions(screen.getByLabelText("Status"), "failed");
    expect(await screen.findByText("No payment intents match these filters.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
  });

  it("searches by description through q and clears back to the full list", async () => {
    renderApp("/payments");
    await signIn();
    const user = setupUser();

    await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT);

    await user.type(screen.getByLabelText("Search"), "Invoice 2026-101");
    await user.click(screen.getByRole("button", { name: "Search" }));
    await waitFor(() => {
      expect(screen.queryByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ })).not.toBeInTheDocument();
    }, FIND_TIMEOUT);
    expect(screen.getByRole("row", { name: /pi_4hb5n45x6xyrmm60dcyg3tz5n6/ })).toBeInTheDocument();
    expect(screen.getByText("Page 1")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Clear search" }));
    expect(await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT)).toBeInTheDocument();
  });

  it("filters by the created date range and reports an empty page", async () => {
    renderApp("/payments");
    await signIn();
    const user = setupUser();

    await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT);

    await user.type(screen.getByLabelText("Created from"), "2030-01-01T00:00");
    expect(await screen.findByText("No payment intents match these filters.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Previous" })).toBeDisabled();
  });

  it("marks only the payments whose review is pending", async () => {
    const example = specExamples.reviewPaymentIntent as PaymentIntent;
    server.use(
      http.get("/v1/payment_intents", () =>
        HttpResponse.json({
          data: [
            { ...example, id: "pi_held", state: "processing", review_status: "pending" },
            { ...example, id: "pi_approved", review_status: "approved" },
            { ...example, id: "pi_rejected", state: "failed", review_status: "rejected" },
            { ...example, id: "pi_never_held", review_status: undefined },
          ],
          next_cursor: null,
        }),
      ),
    );
    renderApp("/payments");
    await signIn();

    const held = await screen.findByRole("row", { name: /pi_held/ }, FIND_TIMEOUT);
    expect(within(held).getByText("processing")).toBeInTheDocument();
    expect(within(held).getByText("in review")).toBeInTheDocument();
    expect(screen.getAllByText("in review")).toHaveLength(1);
  });

  it("defaults the created-to filter to the end of the API's simulated business day", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(BROWSER_NOW);
    const createdTo: (string | null)[] = [];
    server.use(
      http.get("/v1/payment_intents", ({ request }) => {
        createdTo.push(new URL(request.url).searchParams.get("created_to"));
        return HttpResponse.json({ data: [], next_cursor: null });
      }),
    );

    renderApp("/payments");
    await signIn();

    const input = screen.getByLabelText("Created to");
    await waitFor(
      () => expect(input).toHaveValue(toLocalDateTimeInput(endOfUtcDay(API_NOW), { seconds: false })),
      FIND_TIMEOUT,
    );
    expect(input).not.toHaveValue(toLocalDateTimeInput(endOfUtcDay(BROWSER_NOW), { seconds: false }));
    await waitFor(() => expect(createdTo).toContain(endOfUtcDay(API_NOW).toISOString()), FIND_TIMEOUT);
  });
});
