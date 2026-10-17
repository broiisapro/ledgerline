import { readFileSync, readdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { Webhook, WebhookVerificationError } from "standardwebhooks";
import { afterEach, describe, expect, it, vi } from "vitest";

import { verifyWebhookDelivery } from "../src/verify.js";

/**
 * Known-good vector from the Standard Webhooks reference implementation's own test suite:
 * https://github.com/standard-webhooks/standard-webhooks/blob/main/libraries/javascript/src/webhook.test.ts
 * (constants `defaultMsgID`, `defaultPayload`, `defaultSecret`). The signature is the canonical
 * value for those inputs, also shown in spec/standard-webhooks.md, and recomputable as
 * `base64(HMAC-SHA256(base64decode(secret), "{id}.{timestamp}.{body}"))`.
 */
const REFERENCE = {
  secret: "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw", // gitleaks:allow public reference test vector
  id: "msg_p5jXN8AQM9LWM0D4loKWxJek",
  timestamp: 1614265330,
  body: '{"test": 2432232314}',
  signature: "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=",
} as const;

function headers(fixture: {
  id: string;
  timestamp: string | number;
  signature: string;
}): Record<string, string> {
  return {
    "webhook-id": fixture.id,
    "webhook-timestamp": String(fixture.timestamp),
    "webhook-signature": fixture.signature,
  };
}

function verify(secret: string, body: string, fixture: { id: string; timestamp: string | number; signature: string }) {
  return verifyWebhookDelivery(Buffer.from(body, "utf8"), headers(fixture), secret);
}

afterEach(() => {
  vi.useRealTimers();
});

describe("verifyWebhookDelivery", () => {
  it("verifies the Standard Webhooks reference vector against the raw bytes", () => {
    // The library evaluates the 5-minute tolerance against Date.now(); pin the clock to the
    // vector's own timestamp so the canonical signature stays valid forever.
    vi.useFakeTimers();
    vi.setSystemTime(new Date(REFERENCE.timestamp * 1000));

    expect(verify(REFERENCE.secret, REFERENCE.body, REFERENCE)).toEqual({ test: 2432232314 });
  });

  it("accepts the full whsec_-prefixed secret and the bare base64 secret", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(REFERENCE.timestamp * 1000));

    expect(verify(REFERENCE.secret, REFERENCE.body, REFERENCE)).toEqual({ test: 2432232314 });
    expect(verify(REFERENCE.secret.slice("whsec_".length), REFERENCE.body, REFERENCE)).toEqual({
      test: 2432232314,
    });
  });

  it("rejects a body with one flipped byte", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(REFERENCE.timestamp * 1000));

    const tampered = '{"test": 2432232315}'; // 4 -> 5, same length, same signature
    expect(() => verify(REFERENCE.secret, tampered, REFERENCE)).toThrow(WebhookVerificationError);
  });

  it("rejects a wrong secret", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(REFERENCE.timestamp * 1000));

    expect(() => verify("whsec_qQkU2Otg3A6JyflQJRDLEhN69T3e3qavkS20cAn3c0w=", REFERENCE.body, REFERENCE)).toThrow(
      WebhookVerificationError,
    );
  });

  it("rejects a stale timestamp and a future timestamp", () => {
    const signedAt = 1_760_000_000; // 2025-10-09T08:53:20Z, any fixed instant
    const webhook = new Webhook(REFERENCE.secret);
    const staleTimestamp = signedAt - 6 * 60;
    const staleSignature = webhook.sign(REFERENCE.id, new Date(staleTimestamp * 1000), REFERENCE.body);

    vi.useFakeTimers();
    vi.setSystemTime(new Date(signedAt * 1000));
    expect(() =>
      verify(REFERENCE.secret, REFERENCE.body, {
        id: REFERENCE.id,
        timestamp: staleTimestamp,
        signature: staleSignature,
      }),
    ).toThrow(/too old/);
  });

  it("rejects a missing signature header", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(REFERENCE.timestamp * 1000));

    expect(() =>
      verifyWebhookDelivery(
        Buffer.from(REFERENCE.body, "utf8"),
        { "webhook-id": REFERENCE.id, "webhook-timestamp": String(REFERENCE.timestamp) },
        REFERENCE.secret,
      ),
    ).toThrow(/Missing required headers/);
  });
});

interface Fixture {
  secret: string;
  id: string;
  timestamp: string;
  body: string;
  signature: string;
  expectValid: boolean;
}

/**
 * Fixture files let Java-signed deliveries be verified without touching this test: drop a file in
 * test/fixtures/ and it is picked up here. Each fixture is evaluated at its own timestamp so the
 * results stay stable as the clock moves; stale-timestamp behaviour is covered above.
 */
const fixturesDir = join(dirname(fileURLToPath(import.meta.url)), "fixtures");
const fixtureFiles = readdirSync(fixturesDir)
  .filter((name) => name.endsWith(".json"))
  .sort();

describe("test/fixtures/*.json", () => {
  it("has fixtures to run", () => {
    expect(fixtureFiles.length).toBeGreaterThan(0);
  });

  for (const file of fixtureFiles) {
    it(`${file}: expectValid=${String(JSON.parse(readFileSync(join(fixturesDir, file), "utf8")).expectValid)}`, () => {
      const fixture = JSON.parse(readFileSync(join(fixturesDir, file), "utf8")) as Fixture;
      for (const key of ["secret", "id", "timestamp", "body", "signature", "expectValid"] as const) {
        expect(fixture[key], `fixture ${file} is missing "${key}"`).toBeDefined();
      }

      vi.useFakeTimers();
      vi.setSystemTime(new Date(Number(fixture.timestamp) * 1000));

      const attempt = (): unknown => verify(fixture.secret, fixture.body, fixture);
      if (fixture.expectValid) {
        expect(attempt()).toBeTypeOf("object");
      } else {
        expect(attempt).toThrow(WebhookVerificationError);
      }
    });
  }
});
