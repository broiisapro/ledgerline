package dev.ledgerline.load;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * The seeded account feeder (FR-1.28). It reads one account id per line from
 * {@code LEDGERLINE_LOAD_ACCOUNTS} (default {@code src/gatling/resources/accounts.csv}) when the
 * seed data has produced that file; otherwise it derives 1,000 shape-valid synthetic {@code acct_}
 * ids from the seed so the skeleton runs standalone. Wave 3 feeds the real seeded accounts.
 */
final class LoadAccounts {

    static final int ACCOUNT_COUNT = 1_000;
    private static final char[] CROCKFORD = "0123456789abcdefghjkmnpqrstvwxyz".toCharArray();

    private LoadAccounts() {
    }

    /** An endless feeder of transfers among the accounts; every entry is a fresh pair and amount. */
    static Iterator<Map<String, Object>> transfers(long seed) {
        List<String> accounts = accountIds(seed);
        SplittableRandom random = new SplittableRandom(seed);
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public Map<String, Object> next() {
                String from = accounts.get(random.nextInt(accounts.size()));
                String to = accounts.get(random.nextInt(accounts.size()));
                return Map.of(
                        "from_account", from,
                        "to_account", to,
                        "amount_minor", 1 + random.nextInt(10_000));
            }
        };
    }

    /** The two hot accounts, every transfer between them. */
    static Iterator<Map<String, Object>> hotAccounts(long seed) {
        List<String> accounts = accountIds(seed);
        String first = accounts.get(0);
        String second = accounts.size() > 1 ? accounts.get(1) : accounts.get(0);
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public Map<String, Object> next() {
                return Map.of("from_account", first, "to_account", second, "amount_minor", 1);
            }
        };
    }

    private static List<String> accountIds(long seed) {
        Path csv = Path.of(System.getenv().getOrDefault("LEDGERLINE_LOAD_ACCOUNTS",
                "src/gatling/resources/accounts.csv"));
        if (Files.isRegularFile(csv)) {
            try {
                List<String> ids = new ArrayList<>();
                for (String line : Files.readAllLines(csv, StandardCharsets.UTF_8)) {
                    String id = line.trim();
                    if (!id.isEmpty()) {
                        ids.add(id);
                    }
                }
                if (!ids.isEmpty()) {
                    return ids;
                }
            } catch (IOException failure) {
                throw new IllegalStateException("cannot read " + csv, failure);
            }
        }
        List<String> synthetic = new ArrayList<>(ACCOUNT_COUNT);
        for (int index = 0; index < ACCOUNT_COUNT; index++) {
            synthetic.add(syntheticId(seed, index));
        }
        return synthetic;
    }

    /** A shape-valid id in the api's format: {@code acct_} plus 26 Crockford base32 characters. */
    private static String syntheticId(long seed, int index) {
        SplittableRandom bits = new SplittableRandom(seed * 31 + index);
        StringBuilder id = new StringBuilder("acct_");
        for (int i = 0; i < 26; i++) {
            id.append(CROCKFORD[bits.nextInt(CROCKFORD.length)]);
        }
        return id.toString();
    }
}
