import http from "node:http";
import type { AddressInfo } from "node:net";

import { expect, test as base } from "@playwright/test";

/**
 * A throwaway HTTP receiver for the webhook test. It listens on an ephemeral port on the host and
 * answers every request with 204, so the API container can deliver to it through
 * `host.docker.internal` (the compose network's route back to the Mac).
 *
 * It exists because the compose `webhook-sink` verifies Standard Webhooks signatures against a
 * secret fixed at container start, while the API mints a new endpoint secret per registration; the
 * sink's local-only secret registration arrives with the Wave 3 webhook work (#125). Until then
 * this receiver gives the suite a delivery that actually succeeds, which is what the resend
 * assertion needs: the API answers `409` when a delivery is still pending.
 *
 * The signature itself is covered by `WebhookSignatureTest` and the sink's own suite; this fixture
 * only has to answer.
 */
export interface WebhookReceiver {
  /** The URL to register on the endpoint; the API reaches it across the Docker bridge. */
  url: string;
  /** Every request received so far, in arrival order. */
  received: () => Array<{ webhookId: string; body: string }>;
}

/* eslint-disable react-hooks/rules-of-hooks -- Playwright's fixture teardown callback is named `use`; it is not a React hook. */
export const test = base.extend<{ receiver: WebhookReceiver }>({
  // Playwright parses the fixture signature and requires an object destructuring pattern here.
  // eslint-disable-next-line no-empty-pattern
  receiver: async ({}, use) => {
    const received: Array<{ webhookId: string; body: string }> = [];
    const server = http.createServer((request, response) => {
      let body = "";
      request.setEncoding("utf8");
      request.on("data", (chunk: string) => {
        body += chunk;
      });
      request.on("end", () => {
        received.push({ webhookId: String(request.headers["webhook-id"] ?? ""), body });
        response.writeHead(204);
        response.end();
      });
    });

    await new Promise<void>((resolve) => server.listen(0, "0.0.0.0", resolve));
    const { port } = server.address() as AddressInfo;
    await use({
      url: `http://host.docker.internal:${port}/hooks`,
      received: () => received,
    });
    await new Promise<void>((resolve, reject) => {
      server.close((error) => (error === undefined ? resolve() : reject(error)));
    });
  },
});

export { expect };
