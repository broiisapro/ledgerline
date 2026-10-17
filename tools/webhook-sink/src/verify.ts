import { Webhook, WebhookVerificationError } from "standardwebhooks";

/**
 * Standard Webhooks headers, exactly as the dispatcher sends them.
 *
 * `verify()` from the `standardwebhooks` package strips the `whsec_` prefix from the secret and
 * base64-decodes the remainder, then recomputes
 * `base64(HMAC-SHA256(secret, "{webhook-id}.{webhook-timestamp}.{raw body}"))` and compares it in
 * constant time. The payload must be the raw request bytes: re-serialising parsed JSON changes
 * the body and invalidates the signature.
 */
export interface WebhookHeaders {
  "webhook-id"?: string | string[] | undefined;
  "webhook-timestamp"?: string | string[] | undefined;
  "webhook-signature"?: string | string[] | undefined;
}

/**
 * Header bag accepted by `verifyWebhookDelivery`; compatible with node's `IncomingHttpHeaders`.
 * The three Standard Webhooks headers (`webhook-id`, `webhook-timestamp`, `webhook-signature`)
 * are the only ones read.
 */
export type WebhookHeaderBag = Record<string, string | string[] | undefined>;

export { WebhookVerificationError };

function first(value: string | string[] | undefined): string | undefined {
  return Array.isArray(value) ? value[0] : value;
}

/**
 * Verifies a delivery against `secret` and returns the parsed JSON body.
 *
 * Throws `WebhookVerificationError` when a required header is missing, the timestamp is more than
 * five minutes old or in the future, or no `v1` signature matches.
 */
export function verifyWebhookDelivery(
  rawBody: Buffer | string,
  headers: WebhookHeaderBag,
  secret: string,
): unknown {
  const webhook = new Webhook(secret);
  const normalized: Record<string, string> = {};
  for (const name of ["webhook-id", "webhook-timestamp", "webhook-signature"] as const) {
    const value = first(headers[name]);
    if (value !== undefined) {
      normalized[name] = value;
    }
  }
  return webhook.verify(rawBody, normalized);
}
