package dev.ledgerline.api.recon;

import java.util.Arrays;
import java.util.Optional;

/** Whose settlement file a run covers. */
public enum ReconRunType {

    /** The card processor's file. */
    CARD("card"),
    /** The bank rail's file. */
    RAIL("rail");

    private final String wireName;

    ReconRunType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static Optional<ReconRunType> fromWire(String name) {
        return Arrays.stream(values()).filter(type -> type.wireName.equals(name)).findFirst();
    }
}
