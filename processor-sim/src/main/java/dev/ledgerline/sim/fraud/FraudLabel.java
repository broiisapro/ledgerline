package dev.ledgerline.sim.fraud;

import java.util.Locale;

/** What a simulated payment really is, whatever the risk rules make of it. */
public enum FraudLabel {
    NORMAL,
    /** One of many small payments with the same card within seconds, to see whether it works. */
    CARD_TESTING,
    /** Far more than this merchant's customers usually spend. */
    OUTSIZED_AMOUNT,
    /** A card used from a country it was not issued in. */
    COUNTRY_MISMATCH,
    /** One of a series of payments that are all refunded. */
    REFUND_ABUSE;

    /** The name labels are stored under. */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static FraudLabel fromWireName(String name) {
        return valueOf(name.toUpperCase(Locale.ROOT));
    }

    public boolean isFraud() {
        return this != NORMAL;
    }
}
