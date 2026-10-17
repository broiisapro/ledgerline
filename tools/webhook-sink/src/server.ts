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
 * - `GET /received` lists the recorded deliveries.
 * - `GET /health` answers 200 for compose health checks.
 */
export function createSinkServer(options: SinkOptions): Server {
  const store = options.store ?? new DeliveryStore();
  const now = options.now ?? ((): Date => new Date());
  const maxBodyBytes = options.maxBodyBytes ?? MAX_BODY_BYTES;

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
        event = verifyWebhookDelivery(rawBody, req.headers, options.secret);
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
    console.log(`[webhook-sink] listening on http://localhost:${port} (POST /hooks, GET /received, GET /health)`);
  });
}
