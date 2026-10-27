import { http, HttpResponse } from "msw";
import { screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { MOCK_API_KEY_ID, MOCK_API_KEY_SECRET, type ApiKey } from "../../mocks/handlers";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

const FULL_KEY_PATTERN = /sk_test_\w{20,}/;

async function renderApiKeys() {
  renderApp("/api-keys");
  await signIn();
  await screen.findByRole("heading", { name: "API keys" }, FIND_TIMEOUT);
}

describe("api keys page", () => {
  it("lists the keys with their prefix only", async () => {
    await renderApiKeys();

    expect(await screen.findByText("Production server", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getByText("sk_test_9fK2…")).toBeInTheDocument();
    expect(screen.getByText("sk_test_6pM4…")).toBeInTheDocument();
    expect(screen.getAllByText("active")).toHaveLength(1);
    // The revoked key shows its status badge and the revocation time in the actions column.
    expect(screen.getAllByText("revoked")).toHaveLength(2);
    expect(screen.queryByText(FULL_KEY_PATTERN)).not.toBeInTheDocument();
  });

  it("creates a key, reveals the secret once and removes it after closing", async () => {
    let capturedCsrf: string | null = null;
    let capturedIdempotencyKey: string | null = null;
    let capturedBody: unknown = null;
    server.use(
      http.post("/v1/api_keys", async ({ request }) => {
        capturedCsrf = request.headers.get("X-CSRF-Token");
        capturedIdempotencyKey = request.headers.get("Idempotency-Key");
        capturedBody = await request.json();
        const created: ApiKey = {
          id: MOCK_API_KEY_ID,
          name: "CI runner",
          display_prefix: "sk_test_mock",
          status: "active",
          default_api_version: "2027-02-01",
          secret: MOCK_API_KEY_SECRET,
          created_at: "2026-10-17T16:10:00Z",
        };
        return HttpResponse.json(created, { status: 201 });
      }),
    );

    await renderApiKeys();
    const user = setupUser();

    await user.click(screen.getByRole("button", { name: "Create key" }));
    const dialog = await screen.findByRole("dialog", { name: "Create API key" }, FIND_TIMEOUT);
    await user.type(within(dialog).getByLabelText("Name"), "CI runner");
    await user.click(within(dialog).getByRole("button", { name: "Create key" }));

    const reveal = await screen.findByRole("dialog", { name: "API key secret" }, FIND_TIMEOUT);
    expect(within(reveal).getByText(MOCK_API_KEY_SECRET)).toBeInTheDocument();
    expect(within(reveal).getByText(/You won't see this again/)).toBeInTheDocument();
    expect(capturedCsrf).toBe("csrf_mock_9y2m4vq7xk1p");
    expect(capturedIdempotencyKey).not.toBeNull();
    expect(capturedBody).toEqual({ name: "CI runner" });

    await user.click(within(reveal).getByRole("button", { name: "Close" }));
    expect(screen.queryByText(MOCK_API_KEY_SECRET)).not.toBeInTheDocument();
    expect(screen.queryByRole("dialog", { name: "API key secret" })).not.toBeInTheDocument();
  });

  it("rolls a key and shows the new secret once", async () => {
    let capturedCsrf: string | null = null;
    server.use(
      http.post("/v1/api_keys/:id/roll", ({ request, params }) => {
        capturedCsrf = request.headers.get("X-CSRF-Token");
        const rolled: ApiKey = {
          id: String(params.id),
          name: "Production server",
          display_prefix: "sk_test_roll",
          status: "active",
          default_api_version: "2027-02-01",
          secret: `${MOCK_API_KEY_SECRET}_rolled`,
          rolled_at: "2026-10-17T16:20:00Z",
          created_at: "2026-10-17T14:03:21Z",
        };
        return HttpResponse.json(rolled);
      }),
    );

    await renderApiKeys();
    const user = setupUser();

    await user.click(await screen.findByRole("button", { name: "Roll" }, FIND_TIMEOUT));
    const confirm = await screen.findByRole("dialog", { name: "Roll API key" }, FIND_TIMEOUT);
    expect(within(confirm).getByText(/previous\s+secret stops working/)).toBeInTheDocument();
    await user.click(within(confirm).getByRole("button", { name: "Roll key" }));

    const reveal = await screen.findByRole("dialog", { name: "API key secret" }, FIND_TIMEOUT);
    expect(within(reveal).getByText(`${MOCK_API_KEY_SECRET}_rolled`)).toBeInTheDocument();
    expect(capturedCsrf).toBe("csrf_mock_9y2m4vq7xk1p");

    await user.click(within(reveal).getByRole("button", { name: "Close" }));
    expect(screen.queryByText(`${MOCK_API_KEY_SECRET}_rolled`)).not.toBeInTheDocument();
  });

  it("revokes a key after confirmation", async () => {
    await renderApiKeys();
    const user = setupUser();

    expect(await screen.findByText("Production server", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getAllByText("revoked")).toHaveLength(2);

    await user.click(screen.getByRole("button", { name: "Revoke" }));
    const confirm = await screen.findByRole("dialog", { name: "Revoke API key" }, FIND_TIMEOUT);
    expect(within(confirm).getByText(/cannot be undone/)).toBeInTheDocument();
    await user.click(within(confirm).getByRole("button", { name: "Revoke key" }));

    expect(await screen.findByText(/revoked\./, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getAllByText("revoked")).toHaveLength(4);
    }, FIND_TIMEOUT);
    expect(screen.queryByRole("button", { name: "Revoke" })).not.toBeInTheDocument();
  });
});
