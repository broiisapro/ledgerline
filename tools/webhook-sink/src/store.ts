/**
 * In-memory delivery log. Recorded deliveries are keyed by `webhook-id` so re-deliveries of the
 * same event are deduplicated: a receiver is expected to be idempotent on the webhook id because
 * deliveries are retried at least once.
 */
export interface ReceivedDelivery {
  /** The delivery's `webhook-id` (the event id). */
  id: string;
  /** When the sink recorded the delivery, RFC 3339. */
  received_at: string;
  /** The raw request body as UTF-8 text. */
  body: string;
  /** The parsed JSON body when it is valid JSON. */
  event?: unknown;
  /** How many times this id was delivered; 1 on the first successful verification. */
  deliveries: number;
}

export class DeliveryStore {
  readonly #byId = new Map<string, ReceivedDelivery>();

  /**
   * Records a verified delivery. Returns `true` when the id had been seen before (a duplicate
   * delivery), which is not an error: the sink still answers 204 and the original record wins.
   */
  record(delivery: Omit<ReceivedDelivery, "deliveries">): boolean {
    const existing = this.#byId.get(delivery.id);
    if (existing !== undefined) {
      existing.deliveries += 1;
      return true;
    }
    this.#byId.set(delivery.id, { ...delivery, deliveries: 1 });
    return false;
  }

  list(): ReceivedDelivery[] {
    return [...this.#byId.values()];
  }

  clear(): void {
    this.#byId.clear();
  }

  get size(): number {
    return this.#byId.size;
  }
}
