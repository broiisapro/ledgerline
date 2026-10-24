package dev.ledgerline.load;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The seeded-account and API-key feeder (FR-1.28). The Wave 3 seed writes the demo merchant's
 * 1,000 transfer accounts to {@code loadtest/build/seed/accounts.csv}; the same file may also carry
 * the bearer key, and the seed can write the key to {@code loadtest/build/seed/api-key.txt}
 * instead. {@code LEDGERLINE_LOAD_ACCOUNTS} and {@code LEDGERLINE_LOAD_API_KEY_FILE} override both
 * paths, and {@code LEDGERLINE_LOAD_API_KEY} overrides the file search entirely.
 *
 * <p>The reader is deliberately tolerant: blank lines and a CSV header are skipped, any
 * {@code acct_} id in a row is used, and a {@code sk_test_} value found in the file is kept as the
 * key fallback. When no seed file exists it derives 1,000 shape-valid synthetic ids, so the
 * simulations still compile and run standalone against a hand-provisioned merchant.
 */
final class LoadAccounts {

    static final int ACCOUNT_COUNT = 1_000;

    private static final Pattern ACCOUNT = Pattern.compile("acct_[0-9a-hjkmnp-tv-z]{26}");
    private static final Pattern API_KEY = Pattern.compile("sk_test_[A-Za-z0-9]+");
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

    /**
     * The bearer key for the seeded merchant: the environment variable first, then the key file,
     * then a {@code sk_test_} value found in the accounts file.
     */
    static String requireApiKey() {
        String fromEnvironment = System.getenv("LEDGERLINE_LOAD_API_KEY");
        if (fromEnvironment != null && !fromEnvironment.isBlank()) {
            return fromEnvironment.trim();
        }
        for (Path keyFile : candidates("build/seed/api-key.txt")) {
            if (Files.isRegularFile(keyFile)) {
                Optional<String> key = firstMatch(read(keyFile), API_KEY);
                if (key.isPresent()) {
                    return key.get();
                }
            }
        }
        for (Path accountsFile : candidates("build/seed/accounts.csv")) {
            Optional<String> key = firstMatch(readOrEmpty(accountsFile), API_KEY);
            if (key.isPresent()) {
                return key.get();
            }
        }
        throw new IllegalStateException("no load-test API key: set LEDGERLINE_LOAD_API_KEY, write the "
                + "seed's key to loadtest/build/seed/api-key.txt, or include it in the accounts file");
    }

    /** The accounts source and its size, printed once by each simulation so a run is auditable. */
    static String describeAccountsSource(long seed) {
        for (Path accountsFile : candidates("build/seed/accounts.csv")) {
            if (Files.isRegularFile(accountsFile)) {
                return accountsFile.toAbsolutePath() + " (" + accountIds(seed).size() + " accounts)";
            }
        }
        return "synthetic ids (" + ACCOUNT_COUNT + " accounts)";
    }

    /** The ids the feeder uses: the seeded file when present, otherwise shape-valid synthetic ids. */
    static List<String> accountIds(long seed) {
        for (Path accountsFile : candidates("build/seed/accounts.csv")) {
            List<String> ids = readOrEmpty(accountsFile).stream()
                    .flatMap(line -> ACCOUNT.matcher(line).results())
                    .map(MatchResult::group)
                    .distinct()
                    .toList();
            if (!ids.isEmpty()) {
                return ids;
            }
        }
        return syntheticIds(seed);
    }

    /** True when the feeder will use real seeded ids rather than the synthetic fallback. */
    static boolean usesSeededAccounts(long seed) {
        for (Path accountsFile : candidates("build/seed/accounts.csv")) {
            if (Files.isRegularFile(accountsFile) && !accountIdsFrom(accountsFile).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static List<String> accountIdsFrom(Path accountsFile) {
        return readOrEmpty(accountsFile).stream()
                .flatMap(line -> ACCOUNT.matcher(line).results())
                .map(MatchResult::group)
                .distinct()
                .toList();
    }

    /**
     * The seeded path first, then the same path relative to the repository root (the Gatling task
     * and the summary writer do not share a working directory), then the legacy fixture location.
     */
    private static List<Path> candidates(String seededPath) {
        String configured = System.getenv("LEDGERLINE_LOAD_ACCOUNTS");
        Stream.Builder<Path> paths = Stream.builder();
        if (configured != null && !configured.isBlank() && seededPath.endsWith("accounts.csv")) {
            paths.add(Path.of(configured));
        }
        String keyFile = System.getenv("LEDGERLINE_LOAD_API_KEY_FILE");
        if (keyFile != null && !keyFile.isBlank() && seededPath.endsWith("api-key.txt")) {
            paths.add(Path.of(keyFile));
        }
        Path seeded = Path.of(seededPath);
        paths.add(seeded);
        paths.add(Path.of("loadtest").resolve(seeded));
        if (seededPath.endsWith("accounts.csv")) {
            paths.add(Path.of("src", "gatling", "resources", "accounts.csv"));
            paths.add(Path.of("loadtest", "src", "gatling", "resources", "accounts.csv"));
        }
        return paths.build().toList();
    }

    private static Optional<String> firstMatch(List<String> lines, Pattern pattern) {
        return lines.stream()
                .flatMap(line -> pattern.matcher(line).results())
                .map(MatchResult::group)
                .findFirst();
    }

    private static List<String> readOrEmpty(Path file) {
        return Files.isRegularFile(file) ? read(file) : List.of();
    }

    private static List<String> read(Path file) {
        try {
            return List.copyOf(Files.readAllLines(file, StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot read " + file, failure);
        }
    }

    /** 1,000 shape-valid ids in the api's format: {@code acct_} plus 26 Crockford characters. */
    private static List<String> syntheticIds(long seed) {
        List<String> synthetic = new ArrayList<>(ACCOUNT_COUNT);
        for (int index = 0; index < ACCOUNT_COUNT; index++) {
            SplittableRandom bits = new SplittableRandom(seed * 31 + index);
            StringBuilder id = new StringBuilder("acct_");
            for (int i = 0; i < 26; i++) {
                id.append(CROCKFORD[bits.nextInt(CROCKFORD.length)]);
            }
            synthetic.add(id.toString());
        }
        return synthetic;
    }
}
