package dev.ledgerline.api.streaming;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** The topics, and which outbox events go to which of them. */
public final class Topics {

    /** Payment intents with their disputes, refunds and money requests. */
    public static final String PAYMENTS = "ledgerline.payments.v1";
    public static final String PAYOUTS = "ledgerline.payouts.v1";

    /** Journal entries. They don't come from the outbox, so no aggregate type leads here. */
    public static final String LEDGER = "ledgerline.ledger.v1";

    static final List<String> ALL = List.of(PAYMENTS, PAYOUTS, LEDGER);

    private static final Map<String, String> BY_AGGREGATE_TYPE = Map.of(
            "payment_intent", PAYMENTS,
            "payment_intent_state", PAYMENTS,
            "refund", PAYMENTS,
            "dispute", PAYMENTS,
            "money_request", PAYMENTS,
            "payout", PAYOUTS);

    private Topics() {
    }

    /** The aggregate types whose events are relayed; the others are only sent as webhooks. */
    static Set<String> aggregateTypes() {
        return BY_AGGREGATE_TYPE.keySet();
    }

    /** The aggregate types whose events go to one of the topics. */
    public static Set<String> aggregateTypesOf(Set<String> topics) {
        return BY_AGGREGATE_TYPE.entrySet().stream()
                .filter(entry -> topics.contains(entry.getValue()))
                .map(Map.Entry::getKey)
                .collect(Collectors.toUnmodifiableSet());
    }

    static String forAggregateType(String aggregateType) {
        String topic = BY_AGGREGATE_TYPE.get(aggregateType);
        if (topic == null) {
            throw new IllegalArgumentException("no topic for aggregate type " + aggregateType);
        }
        return topic;
    }
}
