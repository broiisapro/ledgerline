import { http, HttpResponse } from "msw";
import { screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { MOCK_ENDPOINT_SECRET, problem, type WebhookDelivery, type WebhookEndpoint } from "../../mocks/handlers";
import { specExamples } from "../../mocks/handlers.generated";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { expectNoA11yViolations } from "../../test/axe";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

async function renderWebhooks() {
  renderApp("/webhooks");
  await signIn();
  await screen.findByRole("heading", { name: "Webhooks" }, FIND_TIMEOUT);
}

describe("webhooks page", () => {
  it("lists the endpoints with their status, version and events", async () => {
    await renderWebhooks();
    const region = screen.getByRole("region", { name: "Endpoints" });

    expect(
      await within(region).findByText("https://merchant.example.test/hooks/ledgerline", undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();
    expect(within(region).getByText("enabled")).toBeInTheDocument();
    expect(
      within(region).getByText(/API version 2027-02-01 · 3 event\(s\): payment_intent\.succeeded, payment_intent\.failed, refund\.succeeded/),
    ).toBeInTheDocument();
  });

  it("shows the delivery log with every attempt's code, latency, error class and response", async () => {
    await renderWebhooks();
    const user = setupUser();
    const endpointsRegion = screen.getByRole("region", { name: "Endpoints" });

    await user.click(await within(endpointsRegion).findByRole("button", { name: "View deliveries" }, FIND_TIMEOUT));
    const deliveries = screen.getByRole("region", { name: /Deliveries/ });

    const failed = await within(deliveries).findByText("refund.succeeded", undefined, FIND_TIMEOUT);
    const card = failed.closest("li");
    expect(card).not.toBeNull();
    if (card === null) {
      throw new Error("delivery card is missing");
    }
    expect(within(card).getByText("2 attempt(s)")).toBeInTheDocument();

    await user.click(within(card).getByRole("button", { name: "Show attempts" }));

    const table = await within(card).findByRole("table", undefined, FIND_TIMEOUT);
    expect(within(table).getByText("HTTP 500 · server_error")).toBeInTheDocument();
    expect(within(table).getByText("120 ms")).toBeInTheDocument();
    expect(within(table).getByText("Internal Server Error")).toBeInTheDocument();
    expect(within(table).getByText("timeout")).toBeInTheDocument();
    expect(within(table).getByText("10000 ms")).toBeInTheDocument();
  });

  it("creates an endpoint, reveals the signing secret once and removes it after closing", async () => {
    let capturedCsrf: string | null = null;
    let capturedIdempotencyKey: string | null = null;
    server.use(
      http.post("/v1/webhook_endpoints", async ({ request }) => {
        capturedCsrf = request.headers.get("X-CSRF-Token");
        capturedIdempotencyKey = request.headers.get("Idempotency-Key");
        const body = (await request.json()) as { url: string; enabled_events: string[]; api_version?: string };
        return HttpResponse.json(
          {
            id: "whe_01jq8m5a7r2e4w6y8s0g3f5c9z",
            url: body.url,
            enabled_events: body.enabled_events,
            api_version: body.api_version ?? "2027-02-01",
            status: "enabled",
            secret: MOCK_ENDPOINT_SECRET,
            created_at: "2026-10-17T16:00:00Z",
          },
          { status: 201 },
        );
      }),
    );

    await renderWebhooks();
    const user = setupUser();

    await user.click(screen.getByRole("button", { name: "Create endpoint" }));
    const dialog = await screen.findByRole("dialog", { name: "Create webhook endpoint" }, FIND_TIMEOUT);
    await user.type(within(dialog).getByLabelText("Endpoint URL"), "https://merchant.example.test/hooks/new");
    await user.click(within(dialog).getByLabelText("refund.created"));
    await user.click(within(dialog).getByRole("button", { name: "Create endpoint" }));

    const reveal = await screen.findByRole("dialog", { name: "Signing secret" }, FIND_TIMEOUT);
    expect(within(reveal).getByText(MOCK_ENDPOINT_SECRET)).toBeInTheDocument();
    expect(within(reveal).getByText(/You won't see this again/)).toBeInTheDocument();
    expect(capturedCsrf).toBe("csrf_mock_9y2m4vq7xk1p");
    expect(capturedIdempotencyKey).not.toBeNull();

    await user.click(within(reveal).getByRole("button", { name: "Close" }));
    expect(screen.queryByText(MOCK_ENDPOINT_SECRET)).not.toBeInTheDocument();
    expect(screen.queryByRole("dialog", { name: "Signing secret" })).not.toBeInTheDocument();
    expect(await screen.findByText(/created\./, undefined, FIND_TIMEOUT)).toBeInTheDocument();
  });

  it("resends a delivery", async () => {
    let capturedCsrf: string | null = null;
    server.use(
      http.post("/v1/webhook_deliveries/:id/retry", ({ request, params }) => {
        capturedCsrf = request.headers.get("X-CSRF-Token");
        const queued = specExamples.retryWebhookDelivery as WebhookDelivery;
        return HttpResponse.json({ ...queued, id: String(params.id) }, { status: 202 });
      }),
    );

    await renderWebhooks();
    const user = setupUser();
    const endpointsRegion = screen.getByRole("region", { name: "Endpoints" });

    await user.click(await within(endpointsRegion).findByRole("button", { name: "View deliveries" }, FIND_TIMEOUT));
    const deliveries = screen.getByRole("region", { name: /Deliveries/ });

    const resendButtons = await within(deliveries).findAllByRole("button", { name: "Resend" }, FIND_TIMEOUT);
    const resend = resendButtons[0];
    expect(resend).toBeDefined();
    if (resend === undefined) {
      throw new Error("no resend button rendered");
    }
    await user.click(resend);

    expect(await screen.findByText(/queued for another attempt/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(capturedCsrf).toBe("csrf_mock_9y2m4vq7xk1p");
  });

  it("edits the enabled events and the enabled flag", async () => {
    let capturedBody: unknown = null;
    let capturedCsrf: string | null = null;
    server.use(
      http.patch("/v1/webhook_endpoints/:id", async ({ request }) => {
        capturedBody = await request.json();
        capturedCsrf = request.headers.get("X-CSRF-Token");
        return HttpResponse.json({
          id: "whe_m91a8v7tdct1g1h194mvjat20s",
          url: "https://merchant.example.test/hooks/ledgerline",
          enabled_events: ["payment_intent.succeeded", "payout.paid"],
          api_version: "2027-02-01",
          status: "disabled",
          created_at: "2026-10-17T14:03:21Z",
        });
      }),
    );

    await renderWebhooks();
    const user = setupUser();
    const endpointsRegion = screen.getByRole("region", { name: "Endpoints" });

    await user.click(await within(endpointsRegion).findByRole("button", { name: "Edit" }, FIND_TIMEOUT));
    const dialog = await screen.findByRole("dialog", { name: "Edit webhook endpoint" }, FIND_TIMEOUT);

    expect(within(dialog).getByLabelText("refund.succeeded")).toBeChecked();
    await user.click(within(dialog).getByLabelText("refund.succeeded"));
    await user.click(within(dialog).getByLabelText("payout.paid"));
    await user.click(within(dialog).getByLabelText("Deliveries enabled"));
    await user.click(within(dialog).getByRole("button", { name: "Save endpoint" }));

    expect(await screen.findByText(/updated\./, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(capturedBody).toEqual({
      enabled_events: ["payment_intent.succeeded", "payment_intent.failed", "payout.paid"],
      enabled: false,
    });
    expect(capturedCsrf).toBe("csrf_mock_9y2m4vq7xk1p");
  });
});

describe("rotating a signing secret", () => {
  const rotated = specExamples.rotateWebhookEndpointSecret as Required<WebhookEndpoint>;

  async function openRotateDialog() {
    await renderWebhooks();
    const user = setupUser();
    const endpoints = screen.getByRole("region", { name: "Endpoints" });
    const trigger = await within(endpoints).findByRole("button", { name: "Rotate secret" }, FIND_TIMEOUT);
    await user.click(trigger);
    const dialog = await screen.findByRole("dialog", { name: "Rotate signing secret" }, FIND_TIMEOUT);
    return { user, trigger, dialog };
  }

  it("asks first, then shows the new secret once with the end of the overlap", async () => {
    const requests: Request[] = [];
    server.use(
      http.post("/v1/webhook_endpoints/:id/rotate_secret", ({ request }) => {
        requests.push(request);
        return HttpResponse.json(rotated);
      }),
    );
    const { user, trigger, dialog } = await openRotateDialog();

    expect(within(dialog).getByText(rotated.url)).toBeInTheDocument();
    expect(within(dialog).getByText(/current secret keeps working for\s+24 hours/)).toBeInTheDocument();
    expect(requests).toHaveLength(0);
    await expectNoA11yViolations();

    await user.click(within(dialog).getByRole("button", { name: "Rotate secret" }));
    const reveal = await screen.findByRole("dialog", { name: "New signing secret" }, FIND_TIMEOUT);
    expect(within(reveal).getByText(rotated.secret)).toBeInTheDocument();
    expect(within(reveal).getByText(/You won't see this again/)).toBeInTheDocument();
    expect(reveal.querySelector("time")).toHaveAttribute("datetime", rotated.previous_secret_expires_at);
    await expectNoA11yViolations();

    expect(requests).toHaveLength(1);
    expect(new URL(requests[0]?.url ?? "").pathname).toBe(`/v1/webhook_endpoints/${rotated.id}/rotate_secret`);
    expect(requests[0]?.headers.get("X-CSRF-Token")).toBe("csrf_mock_9y2m4vq7xk1p");
    expect(requests[0]?.headers.get("Idempotency-Key")).toMatch(/^ik_/);

    await user.click(within(reveal).getByRole("button", { name: "Close" }));
    expect(screen.queryByText(rotated.secret)).not.toBeInTheDocument();
    expect(screen.getByText(`Signing secret of endpoint ${rotated.id} rotated.`)).toBeInTheDocument();
    expect(trigger).toHaveFocus();
  });

  it("stays open until the answer arrives, so the new secret can't be missed", async () => {
    let answer: () => void = () => undefined;
    const answered = new Promise<void>((resolve) => {
      answer = resolve;
    });
    server.use(
      http.post("/v1/webhook_endpoints/:id/rotate_secret", async () => {
        await answered;
        return HttpResponse.json(rotated);
      }),
    );
    const { user, dialog } = await openRotateDialog();

    await user.click(within(dialog).getByRole("button", { name: "Rotate secret" }));
    await waitFor(() => expect(within(dialog).getByRole("button", { name: "Rotating…" })).toBeDisabled(), FIND_TIMEOUT);
    await user.keyboard("{Escape}");
    await user.click(within(dialog).getByRole("button", { name: "Close" }));
    expect(dialog).toBeInTheDocument();

    answer();
    const reveal = await screen.findByRole("dialog", { name: "New signing secret" }, FIND_TIMEOUT);
    expect(within(reveal).getByText(rotated.secret)).toBeInTheDocument();
  });

  it("shows why a rotation failed and starts clean the next time", async () => {
    server.use(
      http.post("/v1/webhook_endpoints/:id/rotate_secret", () =>
        HttpResponse.json(problem(404, "not_found", "No webhook endpoint with that id."), { status: 404 }),
      ),
    );
    const { user, trigger, dialog } = await openRotateDialog();

    await user.click(within(dialog).getByRole("button", { name: "Rotate secret" }));
    expect(await within(dialog).findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "No webhook endpoint with that id.",
    );
    expect(screen.queryByRole("dialog", { name: "New signing secret" })).not.toBeInTheDocument();

    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await user.click(trigger);
    const reopened = await screen.findByRole("dialog", { name: "Rotate signing secret" }, FIND_TIMEOUT);
    expect(within(reopened).queryByRole("alert")).not.toBeInTheDocument();
  });

  it("changes nothing when it is cancelled", async () => {
    let requests = 0;
    server.use(
      http.post("/v1/webhook_endpoints/:id/rotate_secret", () => {
        requests += 1;
        return HttpResponse.json(rotated);
      }),
    );
    const { user, dialog } = await openRotateDialog();

    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(requests).toBe(0);
  });
});
