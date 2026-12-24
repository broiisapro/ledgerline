import { http, HttpResponse } from "msw";
import { act, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { components } from "../../api/schema";
import { problem } from "../../mocks/handlers";
import { specExamples } from "../../mocks/handlers.generated";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { expectNoA11yViolations } from "../../test/axe";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

type MoneyRequest = components["schemas"]["MoneyRequest"];

const FIRST = specExamples.createMoneyRequest as MoneyRequest;
const SECOND: MoneyRequest = { ...FIRST, id: "mr_7zq8w5z1t7v9x2c4b6n8m0p3rd", payer_handle: "second@example.test" };

afterEach(() => {
  vi.useRealTimers();
});

/** A rail and an API that hears from it only when the test calls `hear`. */
function simulateRail() {
  const requests = new Map([FIRST, SECOND].map((request) => [request.id, request]));
  const state = { answers: [] as string[], csrf: [] as (string | null)[], reads: 0 };
  const answer = (verb: string, status: MoneyRequest["status"]) =>
    http.post(`/sim-control/rail/requests/:id/${verb}`, ({ params, request }) => {
      state.answers.push(`${verb} ${String(params.id)}`);
      state.csrf.push(request.headers.get("X-CSRF-Token"));
      return HttpResponse.json({ money_request_id: params.id, rail_ref: FIRST.rail_ref, status });
    });
  server.use(
    http.get("/v1/money_requests", ({ request }) => {
      const status = new URL(request.url).searchParams.get("status");
      const data = [...requests.values()].filter((item) => status === null || item.status === status);
      return HttpResponse.json({ data, next_cursor: null });
    }),
    http.get("/v1/money_requests/:id", ({ params }) => {
      state.reads += 1;
      return HttpResponse.json(requests.get(String(params.id)));
    }),
    answer("accept", "accepted"),
    answer("decline", "declined"),
  );
  return {
    state,
    hear: (id: string, status: MoneyRequest["status"]) => requests.set(id, { ...FIRST, id, status }),
  };
}

async function renderSection() {
  renderApp("/simulator");
  await signIn();
  return screen.findByRole("region", { name: "Payer's bank" }, FIND_TIMEOUT);
}

describe("payer's bank", () => {
  it.each([
    ["Accept", "accept", "accepted"],
    ["Decline", "decline", "declined"],
  ] as const)("%s waits for the API before it reports the new status", async (label, verb, status) => {
    const rail = simulateRail();
    const section = await renderSection();
    const user = setupUser();

    await user.click(await within(section).findByRole("button", { name: `${label} ${FIRST.id}` }, FIND_TIMEOUT));

    const sent = await within(section).findByRole("list", { name: "Answers sent" }, FIND_TIMEOUT);
    expect(within(sent).getByRole("status")).toHaveTextContent(/Waiting for the API to hear about it; the request is still requested\./);
    // The API still answers "requested": the section has to ask again and must not claim more.
    await waitFor(() => expect(rail.state.reads).toBeGreaterThanOrEqual(2), FIND_TIMEOUT);
    expect(within(sent).queryByText(/is now/)).not.toBeInTheDocument();
    expect(rail.state.answers).toEqual([`${verb} ${FIRST.id}`]);
    expect(rail.state.csrf).toEqual(["csrf_mock_9y2m4vq7xk1p"]);

    rail.hear(FIRST.id, status);
    await waitFor(
      () => expect(within(sent).getByRole("status")).toHaveTextContent(`${FIRST.id} for $25.00 is now ${status}.`),
      FIND_TIMEOUT,
    );
    const waiting = within(section).getByRole("list", { name: "Requests waiting for the payer" });
    expect(within(waiting).getByText("second@example.test")).toBeInTheDocument();
    expect(within(waiting).queryByRole("button", { name: `${label} ${FIRST.id}` })).not.toBeInTheDocument();
    await expectNoA11yViolations();
  });

  it("reports the status the API has, even when the payer's bank refused an accept", async () => {
    const rail = simulateRail();
    const section = await renderSection();
    const user = setupUser();

    await user.click(await within(section).findByRole("button", { name: `Accept ${FIRST.id}` }, FIND_TIMEOUT));
    rail.hear(FIRST.id, "declined");

    expect(await within(section).findByText(/is now declined\./, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(within(section).queryByText(/is now accepted/)).not.toBeInTheDocument();
  });

  it("stops asking after 30 checks and can start again", async () => {
    const rail = simulateRail();
    const section = await renderSection();
    const user = setupUser();
    const accept = await within(section).findByRole("button", { name: `Accept ${FIRST.id}` }, FIND_TIMEOUT);

    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    await user.click(accept);
    for (let check = 1; check <= 30; check += 1) {
      await vi.waitUntil(() => rail.state.reads >= check, FIND_TIMEOUT);
      await act(async () => vi.advanceTimersByTimeAsync(1000));
    }

    expect(await within(section).findByText(/is still requested after 30 checks/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    await act(async () => vi.advanceTimersByTimeAsync(10_000));
    expect(rail.state.reads).toBe(30);

    rail.hear(FIRST.id, "accepted");
    await user.click(within(section).getByRole("button", { name: `Check again ${FIRST.id}` }));
    expect(await within(section).findByText(/is now accepted\./, undefined, FIND_TIMEOUT)).toBeInTheDocument();
  });

  it("shows why an answer failed and drops a request that is no longer waiting", async () => {
    const rail = simulateRail();
    server.use(
      http.post("/sim-control/rail/requests/:id/accept", () => {
        rail.hear(FIRST.id, "expired");
        return HttpResponse.json(problem(409, "invalid_state_transition", "The request has already expired."), { status: 409 });
      }),
    );
    const section = await renderSection();
    const user = setupUser();

    await user.click(await within(section).findByRole("button", { name: `Accept ${FIRST.id}` }, FIND_TIMEOUT));

    expect(await within(section).findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      `${FIRST.id}: The request has already expired.`,
    );
    await waitFor(
      () => expect(within(section).queryByRole("button", { name: `Accept ${FIRST.id}` })).not.toBeInTheDocument(),
      FIND_TIMEOUT,
    );
    expect(within(section).queryByRole("list", { name: "Answers sent" })).not.toBeInTheDocument();
    expect(within(section).getByRole("button", { name: `Accept ${SECOND.id}` })).toBeEnabled();
  });

  it.each([
    [501, "not_implemented"],
    [404, "not_found"],
  ] as const)("keeps the rest of the simulator working when the list answers %d", async (status, code) => {
    server.use(
      http.get("/v1/money_requests", () => HttpResponse.json(problem(status, code, "Money requests are not here."), { status })),
    );
    const section = await renderSection();
    const user = setupUser();

    expect(await within(section).findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent("Money requests are not here.");
    expect(within(section).queryByText(/is waiting for the payer/)).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Run settlement" }));
    expect(await screen.findByText(/^Settlement file for/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(await screen.findByLabelText("Decline rate (0-1)", undefined, FIND_TIMEOUT)).toBeInTheDocument();
  });

  it("says so when no request is waiting", async () => {
    server.use(http.get("/v1/money_requests", () => HttpResponse.json({ data: [] })));
    const section = await renderSection();

    expect(
      await within(section).findByText("No money request is waiting for the payer.", undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();
  });
});
