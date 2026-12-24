import type { AddressInfo } from "node:net";

import { Webhook } from "standardwebhooks";
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from "vitest";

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

  it("replaces the verification secret through PUT /config/secret without restarting", async () => {
    const nextSecret = "whsec_c2Vjb25kLXRlc3Qtc2VjcmV0LW9ubHk=";
    const body = JSON.stringify({ id: "evt_config_secret", type: "payment_intent.succeeded" });

    const change = await fetch(`${baseUrl}/config/secret`, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ secret: nextSecret }),
    });
    expect(change.status).toBe(200);
    await expect(change.json()).resolves.toMatchObject({ configured: true, changed: true });

    // The old secret no longer verifies...
    const stale = await signedRequest(body, "evt_config_secret");
    expect(stale.status).toBe(400);

    // ...and the new one does, proving the runtime replacement is what verification reads.
    const nextSigner = new Webhook(nextSecret);
    const accepted = await fetch(`${baseUrl}/hooks`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "webhook-id": "evt_config_secret",
        "webhook-timestamp": String(Math.floor(Date.now() / 1000)),
        "webhook-signature": nextSigner.sign("evt_config_secret", new Date(), body),
      },
      body,
    });
    expect(accepted.status).toBe(204);

    // The endpoint never echoes the secret back.
    const unchanged = await fetch(`${baseUrl}/config/secret`, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ secret: nextSecret }),
    });
    expect(unchanged.status).toBe(200);
    await expect(unchanged.json()).resolves.toMatchObject({ configured: true, changed: false });

    // Leave the shared test server on its original secret so later tests are order-independent.
    const restored = await fetch(`${baseUrl}/config/secret`, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ secret: SECRET }),
    });
    expect(restored.status).toBe(200);
  });

  it("rejects a malformed secret registration with 400", async () => {
    for (const payload of ['{"secret": ""}', '{"secret": "not-a-whsec-secret"}', "{}", "not json"]) {
      const response = await fetch(`${baseUrl}/config/secret`, {
        method: "PUT",
        headers: { "content-type": "application/json" },
        body: payload,
      });
      expect(response.status).toBe(400);
    }
    expect((await fetch(`${baseUrl}/config/secret`)).status).toBe(405);
  });

  it("moves the signature-tolerance clock for the simulated demo", async () => {
    const simulated = new Date("2026-11-22T06:00:00Z");
    const body = JSON.stringify({ id: "evt_clock", type: "payment_intent.succeeded" });
    const headers = {
      "content-type": "application/json",
      "webhook-id": "evt_clock",
      "webhook-timestamp": String(Math.floor(simulated.getTime() / 1000)),
      "webhook-signature": signer.sign("evt_clock", simulated, body),
    };

    // The reference verifier's five-minute tolerance sees this as far in the future.
    const before = await fetch(`${baseUrl}/hooks`, { method: "POST", headers, body });
    expect(before.status).toBe(400);
    await expect(before.json()).resolves.toMatchObject({ error: "invalid_signature" });

    const configured = await fetch(`${baseUrl}/config/clock`, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ now: simulated.toISOString() }),
    });
    expect(configured.status).toBe(200);
    await expect(configured.json()).resolves.toMatchObject({ configured: true });

    // With the sink's clock at the simulated instant the same delivery verifies.
    const after = await fetch(`${baseUrl}/hooks`, { method: "POST", headers, body });
    expect(after.status).toBe(204);

    // Put the clock back for the tests and processes that share this server.
    const restored = await fetch(`${baseUrl}/config/clock`, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ now: new Date().toISOString() }),
    });
    expect(restored.status).toBe(200);
  });

  it("rejects a malformed clock with 400 and a wrong method with 405", async () => {
    for (const payload of ["{}", '{"now": "not-a-time"}', "not json"]) {
      const response = await fetch(`${baseUrl}/config/clock`, {
        method: "PUT",
        headers: { "content-type": "application/json" },
        body: payload,
      });
      expect(response.status).toBe(400);
    }
    expect((await fetch(`${baseUrl}/config/clock`)).status).toBe(405);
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

describe("a rotated secret", () => {
  const NEXT_SECRET = "whsec_AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="; // gitleaks:allow made-up test value
  const ROTATED_AT = Date.parse("2026-10-17T12:00:00Z");
  const EXPIRES_AT = "2026-10-18T12:00:00.000Z";
  let rotating: ReturnType<typeof createSinkServer>;
  let url = "";

  beforeEach(async () => {
    rotating = createSinkServer({ secret: SECRET });
    await new Promise<void>((resolve) => rotating.listen(0, "127.0.0.1", resolve));
    url = `http://127.0.0.1:${(rotating.address() as AddressInfo).port}`;
  });

  afterEach(async () => {
    await new Promise<void>((resolve, reject) => rotating.close((error) => (error ? reject(error) : resolve())));
  });

  function put(path: string, body: unknown): Promise<Response> {
    return fetch(`${url}${path}`, { method: "PUT", body: JSON.stringify(body) });
  }

  /** The sink's answer to a delivery sent at `at` and signed with these secrets, as the API signs it. */
  async function deliver(at: number, ...secrets: string[]): Promise<number> {
    expect((await put("/config/clock", { now: new Date(at).toISOString() })).status).toBe(200);
    const signature = secrets.map((secret) => new Webhook(secret).sign("evt_rotation", new Date(at), "{}")).join(" ");
    const response = await fetch(`${url}/hooks`, {
      method: "POST",
      headers: {
        "webhook-id": "evt_rotation",
        "webhook-timestamp": String(Math.floor(at / 1000)),
        "webhook-signature": signature,
      },
      body: "{}",
    });
    return response.status;
  }

  it("is accepted next to the new one until it expires, and only the new one after that", async () => {
    const configured = await put("/config/secret", { secret: NEXT_SECRET, previous_secret_expires_at: EXPIRES_AT });
    expect(configured.status).toBe(200);

    const lastMinute = Date.parse(EXPIRES_AT) - 60_000;
    expect(await deliver(ROTATED_AT, SECRET)).toBe(204);
    expect(await deliver(lastMinute, SECRET)).toBe(204);
    expect(await deliver(lastMinute, NEXT_SECRET, SECRET)).toBe(204);
    expect(await deliver(lastMinute, NEXT_SECRET)).toBe(204);

    const expired = Date.parse(EXPIRES_AT);
    expect(await deliver(expired, SECRET)).toBe(400);
    expect(await deliver(expired, NEXT_SECRET)).toBe(204);
  });

  it("still verifies the API's two signatures in a sink that has not switched yet", async () => {
    expect(await deliver(ROTATED_AT, NEXT_SECRET, SECRET)).toBe(204);
    expect(await deliver(ROTATED_AT, NEXT_SECRET)).toBe(400);
  });

  it("stops working at once when no expiry is given", async () => {
    expect((await put("/config/secret", { secret: NEXT_SECRET })).status).toBe(200);

    expect(await deliver(ROTATED_AT, SECRET)).toBe(400);
    expect(await deliver(ROTATED_AT, NEXT_SECRET)).toBe(204);
  });

  it("is kept unchanged when the expiry is not a time", async () => {
    const refused = await put("/config/secret", { secret: NEXT_SECRET, previous_secret_expires_at: "tomorrow" });
    expect(refused.status).toBe(400);
    await expect(refused.json()).resolves.toMatchObject({ error: "invalid_expiry" });

    expect(await deliver(ROTATED_AT, SECRET)).toBe(204);
  });
});
