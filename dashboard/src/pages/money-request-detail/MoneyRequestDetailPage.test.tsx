import { http, HttpResponse } from "msw";
import { screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { components } from "../../api/schema";
import { problem } from "../../mocks/handlers";
import { specExamples } from "../../mocks/handlers.generated";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { expectNoA11yViolations } from "../../test/axe";
import { renderPollingPage } from "../../test/polling";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

type MoneyRequest = components["schemas"]["MoneyRequest"];

const REQUESTED = specExamples.createMoneyRequest as MoneyRequest;
const ACCEPTED = specExamples.getMoneyRequest as MoneyRequest;
const ID = REQUESTED.id;

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

async function renderDetail() {
  renderApp(`/money-requests/${ID}`);
  await signIn();
}

function answerWith(request: () => MoneyRequest) {
  server.use(http.get("/v1/money_requests/:id", () => HttpResponse.json(request())));
}

/** The value shown under a label of the description list. */
function field(label: string): HTMLElement {
  const value = screen.getByText(label, { selector: "dt" }).nextElementSibling;
  if (!(value instanceof HTMLElement)) {
    throw new Error(`no value for ${label}`);
  }
  return value;
}

/** jsdom has no object URLs and does not download, so this records what would be saved. */
function captureDownloads() {
  const saved: { name: string; content: Blob }[] = [];
  const revoked = vi.fn();
  let latest: Blob | null = null;
  vi.stubGlobal(
    "URL",
    class extends URL {
      static override createObjectURL(content: Blob): string {
        latest = content;
        return "blob:test";
      }
      static override revokeObjectURL = revoked;
    },
  );
  vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) {
    if (latest !== null) {
      saved.push({ name: this.download, content: latest });
    }
  });
  return { saved, revoked };
}

describe("money request detail", () => {
  it("shows every field and links both ledger entries", async () => {
    answerWith(() => ({ ...ACCEPTED, posted_entry_id: "je_cy6pqtxvqyzyy8pw0wj51zpjpq" }));
    await renderDetail();

    await screen.findByRole("heading", { name: ID }, FIND_TIMEOUT);
    expect(screen.getByText("accepted")).toBeInTheDocument();
    expect(screen.getByText("$25.00")).toBeInTheDocument();
    expect(field("Payer")).toHaveTextContent("payer@example.test");
    expect(field("Memo")).toHaveTextContent("Invoice 1042");
    expect(field("Currency")).toHaveTextContent("CAD");
    expect(field("Rail reference")).toHaveTextContent("rail_4c1d90aa");
    expect(field("Merchant")).toHaveTextContent(ACCEPTED.merchant_id);
    expect(field("Expires").querySelector("time")).toHaveAttribute("datetime", ACCEPTED.expires_at);
    expect(field("Resolved").querySelector("time")).toHaveAttribute("datetime", ACCEPTED.resolved_at);
    expect(field("Created").querySelector("time")).toHaveAttribute("datetime", ACCEPTED.created_at);
    expect(field("Updated").querySelector("time")).toHaveAttribute("datetime", ACCEPTED.updated_at);
    expect(within(field("Pending ledger entry")).getByRole("link")).toHaveAttribute(
      "href",
      "/ledger?entry=je_tk70ze99cwj132w1jws193rpye",
    );
    expect(within(field("Posted ledger entry")).getByRole("link")).toHaveAttribute(
      "href",
      "/ledger?entry=je_cy6pqtxvqyzyy8pw0wj51zpjpq",
    );
    expect(screen.queryByRole("button", { name: "Cancel request" })).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Money request detail" })).not.toBeInTheDocument();
    await expectNoA11yViolations();
  });

  it("shows the decline code and a dash for every absent field", async () => {
    answerWith(() => ({
      ...REQUESTED,
      status: "declined",
      decline_code: "payer_declined",
      memo: undefined,
      rail_ref: undefined,
    }));
    await renderDetail();

    expect(await screen.findByText("declined: payer_declined", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    for (const label of ["Memo", "Rail reference", "Resolved", "Pending ledger entry", "Posted ledger entry"]) {
      expect(field(label)).toHaveTextContent("—");
    }
  });

  it.each(["requested", "declined", "expired", "cancelled"] as const)(
    "offers no bank message for a request that is %s",
    async (status) => {
      answerWith(() => ({ ...REQUESTED, status }));
      await renderDetail();

      await screen.findByRole("heading", { name: ID }, FIND_TIMEOUT);
      expect(screen.queryByText(/pacs\.008/)).not.toBeInTheDocument();
      expect(screen.queryAllByRole("button", { name: "Cancel request" })).toHaveLength(status === "requested" ? 1 : 0);
    },
  );

  it.each([
    [404, "not_found", `No money request ${ID} for this merchant.`],
    [501, "not_implemented", "GET /v1/money_requests/{id} is not implemented yet."],
  ] as const)("shows the detail of a %d", async (status, code, detail) => {
    server.use(http.get("/v1/money_requests/:id", () => HttpResponse.json(problem(status, code, detail), { status })));
    await renderDetail();

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(detail);
    expect(screen.getByRole("link", { name: "← All money requests" })).toBeInTheDocument();
    await expectNoA11yViolations();
  });

  it("cancels only after the confirmation", async () => {
    const calls: { csrf: string | null; key: string | null }[] = [];
    let current = REQUESTED;
    answerWith(() => current);
    server.use(
      http.post("/v1/money_requests/:id/cancel", ({ request }) => {
        calls.push({ csrf: request.headers.get("X-CSRF-Token"), key: request.headers.get("Idempotency-Key") });
        current = specExamples.cancelMoneyRequest as MoneyRequest;
        return HttpResponse.json(current);
      }),
    );
    await renderDetail();
    const user = setupUser();

    await user.click(await screen.findByRole("button", { name: "Cancel request" }, FIND_TIMEOUT));
    let dialog = await screen.findByRole("dialog", { name: "Cancel this money request?" }, FIND_TIMEOUT);
    await expectNoA11yViolations();
    await user.click(within(dialog).getByRole("button", { name: "Keep request" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(calls).toHaveLength(0);

    await user.click(screen.getByRole("button", { name: "Cancel request" }));
    dialog = await screen.findByRole("dialog", undefined, FIND_TIMEOUT);
    await user.click(within(dialog).getByRole("button", { name: "Cancel request" }));

    expect(await screen.findByText("Money request cancelled.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getByText("cancelled")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Cancel request" })).not.toBeInTheDocument();
    expect(calls).toEqual([{ csrf: "csrf_mock_9y2m4vq7xk1p", key: expect.stringMatching(/^ik_/) as string }]);
  });

  it("shows the detail of a 409 and reloads the request when the payer was faster", async () => {
    let current = REQUESTED;
    answerWith(() => current);
    server.use(
      http.post("/v1/money_requests/:id/cancel", () => {
        current = ACCEPTED;
        return HttpResponse.json(problem(409, "invalid_state_transition", "The money request is already accepted."), {
          status: 409,
        });
      }),
    );
    await renderDetail();
    const user = setupUser();

    await user.click(await screen.findByRole("button", { name: "Cancel request" }, FIND_TIMEOUT));
    const dialog = await screen.findByRole("dialog", undefined, FIND_TIMEOUT);
    await user.click(within(dialog).getByRole("button", { name: "Cancel request" }));

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "The money request is already accepted.",
    );
    expect(await screen.findByText("accepted", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Cancel request" })).not.toBeInTheDocument();
    expect(screen.queryByText("Money request cancelled.")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Download pacs.008" })).toBeInTheDocument();
  });

  it("saves the bank message of an accepted request as an XML file", async () => {
    const { saved, revoked } = captureDownloads();
    await renderDetail();
    const user = setupUser();

    await user.click(await screen.findByRole("button", { name: "Download pacs.008" }, FIND_TIMEOUT));

    await waitFor(() => expect(revoked).toHaveBeenCalledWith("blob:test"), FIND_TIMEOUT);
    expect(saved).toHaveLength(1);
    expect(saved[0]?.name).toBe(`pacs008-${ID}.xml`);
    expect(await saved[0]?.content.text()).toBe(specExamples.getMoneyRequestPacs008);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("shows an error answer to the download instead of saving it", async () => {
    const { saved } = captureDownloads();
    server.use(
      http.get("/v1/money_requests/:id/pacs008", () =>
        HttpResponse.json(problem(501, "not_implemented", "The bank message is not implemented yet."), { status: 501 }),
      ),
    );
    await renderDetail();
    const user = setupUser();

    await user.click(await screen.findByRole("button", { name: "Download pacs.008" }, FIND_TIMEOUT));

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "The bank message is not implemented yet.",
    );
    expect(saved).toEqual([]);
  });
});

describe("a money request that waits for its payer", () => {
  const PATH = `/v1/money_requests/${ID}`;

  it.each(["accepted", "declined", "expired", "cancelled"] as const)(
    "shows by itself that it was %s and then stops asking",
    async (status) => {
      let current = REQUESTED;
      answerWith(() => current);
      const { passTime, requests } = await renderPollingPage(`/money-requests/${ID}`);
      expect(await screen.findByText("requested", undefined, FIND_TIMEOUT)).toBeInTheDocument();
      const before = requests(PATH);

      await passTime(5_000);
      expect(requests(PATH)).toBe(before + 1);
      expect(screen.getByText("requested")).toBeInTheDocument();

      current = { ...ACCEPTED, status };
      await passTime(5_000);
      expect(await screen.findByText(status, undefined, FIND_TIMEOUT)).toBeInTheDocument();
      expect(field("Resolved").querySelector("time")).toHaveAttribute("datetime", ACCEPTED.resolved_at);
      expect(screen.queryByRole("button", { name: "Cancel request" })).not.toBeInTheDocument();

      const atTheEnd = requests(PATH);
      await passTime(10 * 60_000);
      expect(requests(PATH)).toBe(atTheEnd);
    },
  );

  it("keeps the open question, and says so when the payer answers first", async () => {
    let current = REQUESTED;
    let cancels = 0;
    answerWith(() => current);
    server.use(
      http.post("/v1/money_requests/:id/cancel", () => {
        cancels += 1;
        return HttpResponse.json(problem(409, "invalid_state_transition", "Too late."), { status: 409 });
      }),
    );
    const { passTime } = await renderPollingPage(`/money-requests/${ID}`);
    const user = setupUser();
    await user.click(await screen.findByRole("button", { name: "Cancel request" }, FIND_TIMEOUT));
    const dialog = await screen.findByRole("dialog", undefined, FIND_TIMEOUT);
    const confirm = within(dialog).getByRole("button", { name: "Cancel request" });
    confirm.focus();

    current = { ...REQUESTED, memo: "Changed memo" };
    await passTime(5_000);
    expect(await screen.findByText("Changed memo", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(dialog).toBeInTheDocument();
    expect(confirm).toHaveFocus();

    current = ACCEPTED;
    await passTime(5_000);
    expect(await within(dialog).findByRole("status", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "The request is accepted by now, so it can no longer be cancelled.",
    );
    expect(confirm).toBeDisabled();
    await expectNoA11yViolations();
    await user.click(within(dialog).getByRole("button", { name: "Close dialog" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Download pacs.008" })).toBeInTheDocument();
    expect(cancels).toBe(0);
  });
});
