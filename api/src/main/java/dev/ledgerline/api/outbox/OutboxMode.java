package dev.ledgerline.api.outbox;

/**
 * Where committed events are sent ({@code ledgerline.outbox.mode}).
 *
 * <p>Each destination keeps its own record of what it has sent, so a mode that is switched on later
 * starts with everything that waited: nothing is lost, but a merchant's endpoints receive the
 * webhooks of the time in {@link #BROKER} as soon as the mode sends webhooks again.
 */
public enum OutboxMode {

    /** To the merchants' webhook endpoints only. */
    WEBHOOKS(true, false),
    /** To the message broker only. */
    BROKER(false, true),
    /** To both, independently of each other. */
    BOTH(true, true);

    private final boolean webhooks;
    private final boolean broker;

    OutboxMode(boolean webhooks, boolean broker) {
        this.webhooks = webhooks;
        this.broker = broker;
    }

    public boolean sendsWebhooks() {
        return webhooks;
    }

    public boolean sendsToBroker() {
        return broker;
    }
}
