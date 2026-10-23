package dev.ledgerline.load;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies every non-201 load-test response by HTTP status and RFC 9457 problem {@code code}
 * (FR-1.28): the raw error rate says how many requests failed, this report says why. Both the
 * simulations and the summary writer use it, so the counts printed after {@code LOAD RESULT} are
 * the same counts written to {@code build/reports/errors.json}.
 *
 * <p>A response with no HTTP status (a timeout, a connection reset) is counted as
 * {@code 000/no_response}; a non-201 response with no parseable problem code is counted as
 * {@code <status>/no_code}, so an unclassified body is visible instead of silently folded into a
 * neighbour.
 */
public final class LoadErrors {

    /** The status used when the exchange produced no HTTP response at all. */
    public static final String NO_RESPONSE_STATUS = "000";
    /** The code used when the body carried no RFC 9457 {@code code} member. */
    public static final String NO_CODE = "no_code";
    public static final String NO_RESPONSE_CODE = "no_response";
    public static final String NO_ERRORS = "none";

    private static final Pattern PROBLEM_CODE = Pattern.compile("\"code\"\\s*:\\s*\"([^\"]*)\"");
    private static final Comparator<Map.Entry<String, Long>> BY_COUNT_THEN_KEY =
            Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey());

    private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();

    /** Records one response; a 201 is the success the load scenario expects and is not an error. */
    public void record(String status, String body) {
        if ("201".equals(status)) {
            return;
        }
        counts.computeIfAbsent(key(status, body), ignored -> new LongAdder()).increment();
    }

    /** Records an exchange that failed before a response arrived. */
    public void recordNoResponse() {
        counts.computeIfAbsent(key(null, null), ignored -> new LongAdder()).increment();
    }

    /** The {@code <status>/<code>} key a response is counted under. */
    public static String key(String status, String body) {
        if (status == null || status.isBlank()) {
            return NO_RESPONSE_STATUS + "/" + NO_RESPONSE_CODE;
        }
        String code = problemCode(body).orElse(NO_CODE);
        return status + "/" + code;
    }

    /** The RFC 9457 {@code code} member of a problem body, or empty when there is none. */
    public static java.util.Optional<String> problemCode(String body) {
        if (body == null || body.isBlank()) {
            return java.util.Optional.empty();
        }
        Matcher matcher = PROBLEM_CODE.matcher(body);
        return matcher.find() && !matcher.group(1).isBlank()
                ? java.util.Optional.of(matcher.group(1))
                : java.util.Optional.empty();
    }

    public long total() {
        return counts.values().stream().mapToLong(LongAdder::sum).sum();
    }

    /** The counts as {@code <status>/<code> -> n}, largest first, ties by key. */
    public List<Map.Entry<String, Long>> entries() {
        List<Map.Entry<String, Long>> snapshot = new ArrayList<>(counts.size());
        counts.forEach((key, count) -> snapshot.add(Map.entry(key, count.sum())));
        snapshot.sort(BY_COUNT_THEN_KEY);
        return List.copyOf(snapshot);
    }

    /**
     * The one {@code LOAD ERRORS} line: {@code 422/insufficient_funds=17 503/concurrency_conflict=2},
     * or {@code none} when every response was a 201.
     */
    public String line() {
        List<Map.Entry<String, Long>> entries = entries();
        if (entries.isEmpty()) {
            return "LOAD ERRORS: " + NO_ERRORS;
        }
        StringBuilder line = new StringBuilder("LOAD ERRORS:");
        for (Map.Entry<String, Long> entry : entries) {
            line.append(' ').append(entry.getKey()).append('=').append(entry.getValue());
        }
        return line.toString();
    }

    /** Writes the counts to {@code file}; the JSON carries the total so a consumer need not sum. */
    public void write(Path file) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, toJson(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot write " + file, failure);
        }
    }

    String toJson() {
        List<Map.Entry<String, Long>> entries = entries();
        StringBuilder json = new StringBuilder();
        json.append("{\n  \"total\": ").append(total()).append(",\n  \"errors\": [");
        for (int index = 0; index < entries.size(); index++) {
            Map.Entry<String, Long> entry = entries.get(index);
            int slash = entry.getKey().indexOf('/');
            String status = entry.getKey().substring(0, slash);
            String code = entry.getKey().substring(slash + 1);
            json.append(index == 0 ? "\n" : ",\n")
                    .append("    {\"status\": \"").append(escape(status))
                    .append("\", \"code\": \"").append(escape(code))
                    .append("\", \"count\": ").append(entry.getValue()).append('}');
        }
        json.append(entries.isEmpty() ? "]\n}\n" : "\n  ]\n}\n");
        return json.toString();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "LoadErrors%s", entries());
    }
}
