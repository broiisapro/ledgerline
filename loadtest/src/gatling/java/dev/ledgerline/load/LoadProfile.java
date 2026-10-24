package dev.ledgerline.load;

import java.util.Locale;
import java.util.UUID;

/** Shared knobs of the load simulations: the run profile and fresh RFC 8941 idempotency keys. */
final class LoadProfile {

    private LoadProfile() {
    }

    /**
     * {@code full} is the FR-1.28 run: a 30 s warm-up and 120 s at 64 users with the Gatling
     * floors. {@code short} is a 20 s development smoke with no throughput floor, selected with
     * {@code -Dledgerline.load.duration=short} or {@code LEDGERLINE_LOAD_DURATION=short}.
     */
    static boolean shortRun() {
        String configured = System.getProperty("ledgerline.load.duration",
                System.getenv().getOrDefault("LEDGERLINE_LOAD_DURATION", "full"));
        boolean shortRun = "short".equalsIgnoreCase(configured);
        System.out.printf(Locale.ROOT, "LOAD PROFILE: %s%n", shortRun ? "short (20 s, no floors)" : "full");
        return shortRun;
    }

    /**
     * Funding is on by default: the load accounts need working balances so a prior Schemathesis
     * run that drove them to their overdraft limit cannot turn the measured run into a tour of the
     * funds guard. {@code LEDGERLINE_LOAD_FUNDING=off} keeps the pre-funding behaviour for a
     * deliberate error-path test (for example a wrong key that must answer 401).
     */
    static boolean fundingEnabled() {
        String configured = System.getenv().getOrDefault("LEDGERLINE_LOAD_FUNDING", "on");
        boolean enabled = !"off".equalsIgnoreCase(configured.trim());
        System.out.printf(Locale.ROOT, "LOAD FUNDING: %s%n", enabled ? "on" : "off");
        return enabled;
    }

    /**
     * A fresh idempotency key per request in the K32 shape: an RFC 8941 token starting with a
     * letter, {@code ik_} plus 32 hex characters (a bare UUID may start with a digit).
     */
    static String idempotencyKey() {
        return "ik_" + UUID.randomUUID().toString().replace("-", "");
    }
}
