import { http, HttpResponse } from "msw";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { PaymentIntent } from "../../mocks/handlers";
import { specExamples } from "../../mocks/handlers.generated";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

/** A browser clock 30 days behind the mock API's simulated clock (2026-10-17T14:03:21Z). */
const BROWSER_NOW = new Date("2026-09-17T10:00:00Z");
const API_NOW = new Date("2026-10-17T14:03:21Z");

afterEach(() => {
  vi.useRealTimers();
});

async function renderSimulator() {
  renderApp("/simulator");
  await signIn();
  await screen.findByRole("heading", { name: "Create a test payment" }, FIND_TIMEOUT);
}

describe("simulator console", () => {
  it("hides the console and its navigation entry when the session is not in demo mode", async () => {
    server.use(
      http.get("/auth/me", () =>
        HttpResponse.json({ ...(specExamples.getCurrentSession as Record<string, unknown>), demo_mode: false }),
      ),
    );

    renderApp("/simulator");
    // The overridden /auth/me answers with the contract's session example forced out of demo
    // mode, so the app is signed in but the gate hides the console.

    expect(
      await screen.findByText("The simulator console is available in demo mode only.", undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Simulator" })).not.toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "Create a test payment" })).not.toBeInTheDocument();
  });

  it("creates a test payment through the documented tokens and links the timeline", async () => {
    let confirmBody: unknown = null;
    server.use(
      http.post("/v1/payment_intents/:id/confirm", async ({ params, request }) => {
        confirmBody = await request.json();
        const intent: PaymentIntent = {
          id: String(params.id),
          merchant_id: "mch_v6ptrh4c51w9y14ybax0hxdgzg",
          amount_minor: 2500,
          currency: "CAD",
          state: "failed",
          failure_code: "card_declined",
          payment_method: { brand: "visa", last4: "4242", exp_month: 12, exp_year: 2028 },
          refunds: { total_minor: 0, count: 0 },
          metadata: {},
          created_at: "2026-10-17T16:50:00Z",
          updated_at: "2026-10-17T16:50:01Z",
        };
        return HttpResponse.json(intent);
      }),
    );

    await renderSimulator();
    const user = setupUser();

    fireEvent.change(screen.getByLabelText("Amount (minor units)"), { target: { value: "2500" } });
    await user.selectOptions(screen.getByLabelText("Test payment method"), "pm_test_decline_generic");
    await user.click(screen.getByRole("button", { name: "Create payment" }));

    expect(await screen.findByText("$25.00 → failed (card_declined)", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(confirmBody).toEqual({ payment_method: "pm_test_decline_generic" });
    const timelineLink = screen.getByRole("link", { name: /pi_mock/ });
    expect(timelineLink).toHaveAttribute("href", expect.stringMatching(/^\/payments\/pi_mock/));
  });

  it("advances the simulated clock and shows the new instant in local time with UTC on hover", async () => {
    await renderSimulator();
    const user = setupUser();

    fireEvent.change(screen.getByLabelText("Advance by (seconds)"), { target: { value: "86400" } });
    await user.click(screen.getByRole("button", { name: "Advance clock" }));

    const status = await screen.findByText(/Clock advanced by 86400 s/, undefined, FIND_TIMEOUT);
    const time = status.querySelector("time");
    expect(time).not.toBeNull();
    expect(time?.getAttribute("title")).toContain("14:03:21 UTC");
    expect(time?.getAttribute("datetime")).toBe("2026-10-18T14:03:21.000Z");
  });

  it("runs settlement and reconciliation for a business date", async () => {
    await renderSimulator();
    const user = setupUser();

    fireEvent.change(screen.getByLabelText("Settlement date (UTC)"), { target: { value: "2026-10-16" } });
    await user.click(screen.getByRole("button", { name: "Run settlement" }));
    expect(
      await screen.findByText("Settlement file for 2026-10-16: 7 record(s).", undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Run reconciliation" }));
    expect(
      await screen.findByText(/Reconciliation rr_mock\d+: 24 matched, 3 break\(s\)\./, undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();
  });

  it("shows the API's simulated time and defaults the settlement date to its business date", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(BROWSER_NOW);

    await renderSimulator();

    const now = await screen.findByText(/Simulated now:/, undefined, FIND_TIMEOUT);
    const time = now.querySelector("time");
    expect(time?.getAttribute("datetime")).toBe(API_NOW.toISOString());
    expect(time?.getAttribute("title")).toContain("14:03:21 UTC");
    expect(screen.getByLabelText("Settlement date (UTC)")).toHaveValue("2026-10-17");
  });

  it("shows the simulated time after an advance without reloading the page", async () => {
    await renderSimulator();
    const user = setupUser();

    fireEvent.change(screen.getByLabelText("Advance by (seconds)"), { target: { value: "86400" } });
    await user.click(screen.getByRole("button", { name: "Advance clock" }));

    await screen.findByText(/Clock advanced by 86400 s/, undefined, FIND_TIMEOUT);
    const now = screen.getByText(/Simulated now:/);
    await waitFor(
      () => expect(now.querySelector("time")?.getAttribute("datetime")).toBe("2026-10-18T14:03:21.000Z"),
      FIND_TIMEOUT,
    );
  });

  it("edits and saves the processor fault injection", async () => {
    let putBody: unknown = null;
    server.use(
      http.put("/sim-control/faults", async ({ request }) => {
        putBody = await request.json();
        return HttpResponse.json(putBody as Record<string, unknown>);
      }),
    );

    await renderSimulator();
    const user = setupUser();

    const decline = await screen.findByLabelText("Decline rate (0-1)", undefined, FIND_TIMEOUT);
    fireEvent.change(decline, { target: { value: "0.2" } });
    const phantom = screen.getByLabelText("Settlement phantom records");
    fireEvent.change(phantom, { target: { value: "2" } });
    await user.click(screen.getByRole("button", { name: "Save fault settings" }));

    expect(await screen.findByText(/Fault settings saved/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(putBody).toMatchObject({ decline_rate: 0.2, settlement_phantom_count: 2, seed: 20261017 });
  });

  it("can disable the failure injection in one click", async () => {
    let putBody: unknown = null;
    server.use(
      http.put("/sim-control/faults", async ({ request }) => {
        putBody = await request.json();
        return HttpResponse.json(putBody as Record<string, unknown>);
      }),
    );

    await renderSimulator();
    const user = setupUser();

    await screen.findByLabelText("Decline rate (0-1)", undefined, FIND_TIMEOUT);
    await user.click(screen.getByRole("button", { name: "Disable injection" }));
    await user.click(screen.getByRole("button", { name: "Save fault settings" }));

    expect(await screen.findByText(/Fault settings saved/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(putBody).toMatchObject({
      decline_rate: 0,
      timeout_rate: 0,
      error_rate: 0,
      settlement_drop_rate: 0,
      settlement_duplicate_rate: 0,
      settlement_amount_skew_minor: 0,
      settlement_phantom_count: 0,
    });
  });

  it("starts a fresh demo epoch from the Reset demo data button", async () => {
    await renderSimulator();
    const user = setupUser();

    await user.click(screen.getByRole("button", { name: "Reset demo data" }));

    const status = await screen.findByText(/^New demo epoch/, undefined, FIND_TIMEOUT);
    expect(status).toHaveTextContent("mch_7c0t1q2h9f4s6x8m3v5b7n1p2z");
    expect(status).toHaveTextContent("4 seeded payments");
  });
});
