package dev.ledgerline.api.seed;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The demo seed's knobs, bound from {@code ledgerline.seed.*} (environment {@code
 * LEDGERLINE_SEED_*}). Every value has a local default, so the compose service only has to set the
 * mode and the two in-network URLs.
 *
 * @param mode {@code full} seeds the demo merchant, {@code provision} only creates a merchant and
 *     an API key (used by the smoke check for a fresh, isolated merchant)
 * @param email the demo merchant's login
 * @param name the demo merchant's display name
 * @param password the demo login's password (from {@code LEDGERLINE_DEMO_PASSWORD})
 * @param seed the master seed of every demo choice: payment mix, amounts, currencies and refunds
 * @param apiBaseUrl where the seed reaches the running API over HTTP
 * @param sinkBaseUrl where the seed reaches the webhook-sink's control surface
 * @param webhookUrl the URL the API delivers webhooks to (the sink's compose address)
 * @param accountsPath the file the 1,000 load-test account ids are written to
 * @param apiKeyPath the file the demo bearer key is written to for the load test
 * @param paymentIntents how many payment intents to create over the simulated days
 * @param days how many simulated UTC business days to create
 * @param transferAccounts how many load-test accounts to create and export
 * @param reserveMinor the opening capital per currency, which the daily payout leaves in place
 */
@ConfigurationProperties("ledgerline.seed")
public record SeedProperties(
        String mode,
        String email,
        String name,
        String password,
        Long seed,
        String apiBaseUrl,
        String sinkBaseUrl,
        String webhookUrl,
        String accountsPath,
        String apiKeyPath,
        Integer paymentIntents,
        Integer days,
        Integer transferAccounts,
        Long reserveMinor) {

    private static final String DEFAULT_EMAIL = "demo@ledgerline.test";
    private static final String DEFAULT_PASSWORD = "demo-password";
    private static final long DEFAULT_SEED = 20261017L;
    private static final int DEFAULT_PAYMENT_INTENTS = 500;
    private static final int DEFAULT_DAYS = 30;
    private static final int DEFAULT_TRANSFER_ACCOUNTS = 1_000;
    private static final long DEFAULT_RESERVE_MINOR = 1_000_000L;

    public SeedProperties {
        mode = text(mode, "");
        email = text(email, DEFAULT_EMAIL);
        name = text(name, "Ledgerline Demo");
        password = text(password, DEFAULT_PASSWORD);
        seed = seed == null ? DEFAULT_SEED : seed;
        apiBaseUrl = text(apiBaseUrl, "http://localhost:8080");
        sinkBaseUrl = text(sinkBaseUrl, "http://localhost:8090");
        webhookUrl = text(webhookUrl, "http://webhook-sink:8090/hooks");
        accountsPath = text(accountsPath, "/seed/accounts.csv");
        apiKeyPath = text(apiKeyPath, "/seed/api-key.txt");
        paymentIntents = positive(paymentIntents, DEFAULT_PAYMENT_INTENTS, "paymentIntents");
        days = positive(days, DEFAULT_DAYS, "days");
        transferAccounts = positive(transferAccounts, DEFAULT_TRANSFER_ACCOUNTS, "transferAccounts");
        reserveMinor = positive(reserveMinor, DEFAULT_RESERVE_MINOR, "reserveMinor");
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static int positive(Integer value, int fallback, String name) {
        int resolved = value == null ? fallback : value;
        if (resolved < 1) {
            throw new IllegalArgumentException("ledgerline.seed." + name + " must be at least 1: " + resolved);
        }
        return resolved;
    }

    private static long positive(Long value, long fallback, String name) {
        long resolved = value == null ? fallback : value;
        if (resolved < 1) {
            throw new IllegalArgumentException("ledgerline.seed." + name + " must be at least 1: " + resolved);
        }
        return resolved;
    }
}
