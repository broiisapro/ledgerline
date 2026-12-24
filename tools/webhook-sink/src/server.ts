import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { pathToFileURL } from "node:url";

import { DeliveryStore } from "./store.js";
import { WebhookVerificationError, verifyWebhookDelivery } from "./verify.js";

export const DEFAULT_PORT = 8090;

/**
 * Development-only fallback secret. It is the public test vector secret from the Standard
 * Webhooks reference suite, never a real credential; compose and CI always set
 * `WEBHOOK_SINK_SECRET` explicitly.
 */
export const DEV_FALLBACK_SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"; // gitleaks:allow public reference test vector

const MAX_BODY_BYTES = 1024 * 1024;

export interface SinkOptions {
  /** The `whsec_…` secret deliveries are signed with. */
  secret: string;
  store?: DeliveryStore;
  now?: () => Date;
  maxBodyBytes?: number;
}

class BodyTooLargeError extends Error {}

async function readBody(req: IncomingMessage, limit: number): Promise<Buffer> {
  const chunks: Buffer[] = [];
  let total = 0;
  for await (const chunk of req) {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk as string);
    total += buf.length;
    if (total > limit) {
      req.destroy();
      throw new BodyTooLargeError(`request body exceeds ${limit} bytes`);
    }
    chunks.push(buf);
  }
  return Buffer.concat(chunks);
}

function sendJson(res: ServerResponse, status: number, payload: unknown): void {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "content-length": Buffer.byteLength(body),
  });
  res.end(body);
}

function sendNoContent(res: ServerResponse): void {
  res.writeHead(204).end();
}

/**
 * Creates the sink's HTTP server without starting it, so tests can bind an ephemeral port.
 *
 * Routes:
 * - `POST /hooks` verifies `webhook-id`, `webhook-timestamp` and `webhook-signature` against the
 *   configured secret, records the delivery (deduplicated by `webhook-id`) and answers 204.
 *   Any verification failure answers 400.
 * - `PUT /config/secret` replaces the verification secret at runtime. This is test tooling, not a
 *   production API: compose and CI use it so a freshly created webhook endpoint's `whsec_` value
 *   (returned once by the merchant API) can be handed to the sink without restarting it. The
 *   request body is `{"secret": "whsec_..."}`; the secret is never echoed back. After a rotation,
 *   add the API's `previous_secret_expires_at` and the replaced secret verifies until then.
 * - `PUT /config/clock` moves the time the signature's five-minute tolerance is checked against.
 *   The demo runs on a simulated clock that is ahead of wall time, so its signed deliveries are
 *   "too new" for the reference verifier; the seed and the smoke set the sink's clock to the API's
 *   current simulated time after each advance. This is test tooling too; the verifier itself, the
 *   HMAC and the tolerance are the reference library's.
 * - `GET /received` lists the recorded deliveries.
 * - `GET /health` answers 200 for compose health checks.
 */
export function createSinkServer(options: SinkOptions): Server {
  const store = options.store ?? new DeliveryStore();
  const now = options.now ?? ((): Date => new Date());
  const maxBodyBytes = options.maxBodyBytes ?? MAX_BODY_BYTES;
  // Mutable because PUT /config/secret replaces it; verification always reads the current value.
  let secret = options.secret;
  // Secrets replaced by a rotation, which still verify until they expire.
  let replaced: { secret: string; expiresAt: number }[] = [];
  // The offset between the demo's simulated clock and wall time, for PUT /config/clock.
  let clockOffsetMs = 0;

  return createServer((req, res) => {
    handle(req, res).catch((error: unknown) => {
      sendJson(res, 500, { error: "internal_error", detail: String(error) });
    });
  });

  async function handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
    const url = new URL(req.url ?? "/", "http://localhost");
    const path = url.pathname;

    if (path === "/health") {
      if (req.method !== "GET") {
        sendJson(res, 405, { error: "method_not_allowed" });
        return;
      }
      sendJson(res, 200, { status: "ok", received: store.size });
      return;
    }

    if (path === "/received") {
      if (req.method !== "GET") {
        sendJson(res, 405, { error: "method_not_allowed" });
        return;
      }
      const deliveries = store.list();
      sendJson(res, 200, { count: deliveries.length, deliveries });
      return;
    }

    if (path === "/config/secret") {
      if (req.method !== "PUT") {
        sendJson(res, 405, { error: "method_not_allowed" });
        return;
      }
      let rawBody: Buffer;
      try {
        rawBody = await readBody(req, maxBodyBytes);
      } catch (error) {
        if (error instanceof BodyTooLargeError) {
          sendJson(res, 413, { error: "payload_too_large", detail: error.message });
          return;
        }
        throw error;
      }
      let next: unknown;
      try {
        next = JSON.parse(rawBody.toString("utf8"));
      } catch {
        sendJson(res, 400, { error: "invalid_request", detail: "the body must be JSON" });
        return;
      }
      const value = (next as { secret?: unknown } | null)?.secret;
      if (typeof value !== "string" || !value.startsWith("whsec_") || value.length <= "whsec_".length) {
        sendJson(res, 400, {
          error: "invalid_secret",
          detail: 'the body must be {"secret": "whsec_..."} with a Standard Webhooks secret',
        });
        return;
      }
      const expiry = (next as { previous_secret_expires_at?: unknown }).previous_secret_expires_at;
      const expiresAt = typeof expiry === "string" ? Date.parse(expiry) : Number.NaN;
      if (expiry !== undefined && Number.isNaN(expiresAt)) {
        sendJson(res, 400, {
          error: "invalid_expiry",
          detail: "previous_secret_expires_at must be an RFC 3339 instant",
        });
        return;
      }
      if (value === secret) {
        sendJson(res, 200, { configured: true, changed: false });
        return;
      }
      // without an expiry this is a new endpoint's secret, and nothing older is valid any more
      replaced = expiry === undefined ? [] : [{ secret, expiresAt }, ...replaced];
      secret = value;
      console.log("[webhook-sink] verification secret replaced through PUT /config/secret");
      sendJson(res, 200, { configured: true, changed: true });
      return;
    }

    if (path === "/config/clock") {
      if (req.method !== "PUT") {
        sendJson(res, 405, { error: "method_not_allowed" });
        return;
      }
      let rawBody: Buffer;
      try {
        rawBody = await readBody(req, maxBodyBytes);
      } catch (error) {
        if (error instanceof BodyTooLargeError) {
          sendJson(res, 413, { error: "payload_too_large", detail: error.message });
          return;
        }
        throw error;
      }
      let next: unknown;
      try {
        next = JSON.parse(rawBody.toString("utf8"));
      } catch {
        sendJson(res, 400, { error: "invalid_request", detail: "the body must be JSON" });
        return;
      }
      const value = (next as { now?: unknown } | null)?.now;
      const parsed = typeof value === "string" ? Date.parse(value) : Number.NaN;
      if (Number.isNaN(parsed)) {
        sendJson(res, 400, {
          error: "invalid_clock",
          detail: 'the body must be {"now": "<RFC 3339 instant>"}',
        });
        return;
      }
      clockOffsetMs = parsed - Date.now();
      sendJson(res, 200, { configured: true, offset_ms: clockOffsetMs });
      return;
    }

    if (path === "/hooks") {
      if (req.method !== "POST") {
        sendJson(res, 405, { error: "method_not_allowed" });
        return;
      }
      let rawBody: Buffer;
      try {
        rawBody = await readBody(req, maxBodyBytes);
      } catch (error) {
        if (error instanceof BodyTooLargeError) {
          sendJson(res, 413, { error: "payload_too_large", detail: error.message });
          return;
        }
        throw error;
      }

      let event: unknown;
      try {
        // The signature covers the raw bytes, so the verification and the parse both use them.
        // The reference verifier reads Date.now() for its five-minute tolerance; the demo's
        // simulated clock is ahead of wall time, so the sink's configured clock offset is applied
        // only around this call and restored immediately.
        const realNow = Date.now;
        Date.now = () => realNow() + clockOffsetMs;
        try {
          const unexpired = replaced.filter(({ expiresAt }) => Date.now() < expiresAt);
          event = verifyWebhookDelivery(rawBody, req.headers, [secret, ...unexpired.map((old) => old.secret)]);
        } finally {
          Date.now = realNow;
        }
      } catch (error) {
        const detail = error instanceof Error ? error.message : "verification failed";
        const code = error instanceof WebhookVerificationError ? "invalid_signature" : "invalid_request";
        sendJson(res, 400, { error: code, detail });
        return;
      }

      const id = req.headers["webhook-id"];
      const deliveryId = Array.isArray(id) ? (id[0] ?? "") : (id ?? "");
      const duplicate = store.record({
        id: deliveryId,
        received_at: now().toISOString(),
        body: rawBody.toString("utf8"),
        event,
      });
      res.setHeader("x-webhook-duplicate", duplicate ? "true" : "false");
      sendNoContent(res);
      return;
    }

    sendJson(res, 404, { error: "not_found" });
  }
}

/** Reads the sink's runtime configuration from the environment. */
export function sinkConfigFromEnv(env: NodeJS.ProcessEnv = process.env): {
  secret: string;
  port: number;
  secretIsFallback: boolean;
} {
  const configured = env.WEBHOOK_SINK_SECRET;
  const port = Number.parseInt(env.WEBHOOK_SINK_PORT ?? String(DEFAULT_PORT), 10);
  return {
    secret: configured ?? DEV_FALLBACK_SECRET,
    port: Number.isNaN(port) ? DEFAULT_PORT : port,
    secretIsFallback: configured === undefined,
  };
}

function wasStartedDirectly(): boolean {
  const entry = process.argv[1];
  return entry !== undefined && import.meta.url === pathToFileURL(entry).href;
}

if (wasStartedDirectly()) {
  const { secret, port, secretIsFallback } = sinkConfigFromEnv();
  if (secretIsFallback) {
    console.warn(
      "[webhook-sink] WEBHOOK_SINK_SECRET is not set; using the public reference test secret. " +
        "Set WEBHOOK_SINK_SECRET to the endpoint's whsec_ value outside development.",
    );
  }
  const server = createSinkServer({ secret });
  server.listen(port, () => {
    console.log(
      `[webhook-sink] listening on http://localhost:${port} `
        + "(POST /hooks, GET /received, PUT /config/secret, PUT /config/clock, GET /health)",
    );
  });
}
