import type { AddressInfo } from "node:net";

import { Webhook } from "standardwebhooks";
import { afterAll, beforeAll, describe, expect, it } from "vitest";

import { createSinkServer, DEV_FALLBACK_SECRET, sinkConfigFromEnv } from "../src/server.js";
import { DeliveryStore } from "../src/store.js";

const SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"; // gitleaks:allow public reference test vector
const signer = new Webhook(SECRET);

const store = new DeliveryStore();
const server = createSinkServer({ secret: SECRET, store, now: () => new Date("2026-10-17T14:03:21Z") });
let baseUrl = "";

beforeAll(async () => {
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address() as AddressInfo;
  baseUrl = `http://127.0.0.1:${address.port}`;
});

afterAll(async () => {
  await new Promise<void>((resolve, reject) => server.close((error) => (error ? reject(error) : resolve())));
});

function signedRequest(body: string, id: string, timestamp = new Date()): Promise<Response> {
  return fetch(`${baseUrl}/hooks`, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      "webhook-id": id,
      "webhook-timestamp": String(Math.floor(timestamp.getTime() / 1000)),
      "webhook-signature": signer.sign(id, timestamp, body),
    },
    body,
  });
}

describe("webhook sink server", () => {
  it("answers health checks", async () => {
    const response = await fetch(`${baseUrl}/health`);
    expect(response.status).toBe(200);
    await expect(response.json()).resolves.toMatchObject({ status: "ok" });
  });

  it("accepts a signed delivery, lists it, and deduplicates re-deliveries by webhook-id", async () => {
    const body = JSON.stringify({ id: "evt_4wx8983kvvv31p3bjxq7zg9bgm", type: "payment_intent.succeeded" });

    const first = await signedRequest(body, "evt_4wx8983kvvv31p3bjxq7zg9bgm");
    expect(first.status).toBe(204);
    expect(first.headers.get("x-webhook-duplicate")).toBe("false");

    // A retry of the same event keeps the same webhook-id and must not record a second delivery.
    const retry = await signedRequest(body, "evt_4wx8983kvvv31p3bjxq7zg9bgm", new Date(Date.now() + 1000));
    expect(retry.status).toBe(204);
    expect(retry.headers.get("x-webhook-duplicate")).toBe("true");

    const received = await fetch(`${baseUrl}/received`);
    expect(received.status).toBe(200);
    const payload = (await received.json()) as {
      count: number;
      deliveries: Array<{ id: string; received_at: string; event: { type: string } }>;
    };
    expect(payload.count).toBe(1);
    expect(payload.deliveries[0]?.id).toBe("evt_4wx8983kvvv31p3bjxq7zg9bgm");
    expect(payload.deliveries[0]?.received_at).toBe("2026-10-17T14:03:21.000Z");
    expect(payload.deliveries[0]?.event.type).toBe("payment_intent.succeeded");
  });

  it("rejects a tampered body with 400", async () => {
    const response = await fetch(`${baseUrl}/hooks`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "webhook-id": "evt_tampered",
        "webhook-timestamp": String(Math.floor(Date.now() / 1000)),
        "webhook-signature": signer.sign("evt_tampered", new Date(), '{"amount_minor": 10000}'),
      },
      body: '{"amount_minor": 10001}',
    });
    expect(response.status).toBe(400);
    await expect(response.json()).resolves.toMatchObject({ error: "invalid_signature" });
  });

  it("rejects an unsigned request with 400", async () => {
    const response = await fetch(`${baseUrl}/hooks`, { method: "POST", body: "{}" });
    expect(response.status).toBe(400);
    await expect(response.json()).resolves.toMatchObject({ error: "invalid_signature" });
  });

  it("answers 404 for unknown paths and 405 for wrong methods", async () => {
    expect((await fetch(`${baseUrl}/nope`)).status).toBe(404);
    expect((await fetch(`${baseUrl}/hooks`)).status).toBe(405);
  });
});

describe("sinkConfigFromEnv", () => {
  it("uses WEBHOOK_SINK_PORT and WEBHOOK_SINK_SECRET when set", () => {
    expect(sinkConfigFromEnv({ WEBHOOK_SINK_PORT: "9999", WEBHOOK_SINK_SECRET: "whsec_x" })).toEqual({
      secret: "whsec_x",
      port: 9999,
      secretIsFallback: false,
    });
  });

  it("defaults the port to 8090 and reports the fallback secret", () => {
    expect(sinkConfigFromEnv({})).toEqual({
      secret: DEV_FALLBACK_SECRET,
      port: 8090,
      secretIsFallback: true,
    });
  });
});
