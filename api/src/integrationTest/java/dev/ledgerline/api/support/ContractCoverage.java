package dev.ledgerline.api.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultMatcher;
import org.yaml.snakeyaml.Yaml;

/**
 * Tracks which operations of the committed contract have actually been exercised by a
 * contract-validated exchange, so "every endpoint has a contract test" (FR-1.27) is a checkable
 * fact rather than a review opinion.
 *
 * <p>{@link #recording(ResultMatcher)} wraps the Atlassian matcher: the exchange is recorded only
 * after the validator accepted it, so an operation counts as covered when a real request and its
 * response matched the spec. {@link ContractCoverageIT} runs last in the integration suite (the
 * {@code junit-platform.properties} in this source set orders classes by {@code @Order}) and fails
 * when any operation of {@code openapi/ledgerline.yaml} has no recorded exchange.
 */
public final class ContractCoverage {

    private static final Set<String> HTTP_METHODS = Set.of(
            "get", "put", "post", "delete", "options", "head", "patch", "trace");

    /** One documented operation: {@code GET /v1/ledger/accounts/{id}}. */
    public record Operation(String method, String path, String operationId) {

        public String key() {
            return method + " " + path;
        }
    }

    private static final List<Operation> OPERATIONS = loadOperations();
    private static final Map<String, AtomicLong> OBSERVED = new ConcurrentHashMap<>();
    private static final Set<String> UNMATCHED = ConcurrentHashMap.newKeySet();

    private ContractCoverage() {
    }

    /** The matcher to use from a test: validates the exchange, then records the operation it hit. */
    public static ResultMatcher recording(ResultMatcher validator) {
        return result -> {
            validator.match(result);
            record(result);
        };
    }

    private static void record(MvcResult result) {
        String method = result.getRequest().getMethod();
        String requestUri = result.getRequest().getRequestURI();
        for (Operation operation : OPERATIONS) {
            if (operation.method().equals(method) && matches(operation.path(), requestUri)) {
                OBSERVED.computeIfAbsent(operation.key(), key -> new AtomicLong()).incrementAndGet();
                return;
            }
        }
        UNMATCHED.add(method + " " + requestUri);
    }

    /** Every operation in the spec, sorted by path then method. */
    public static List<Operation> operations() {
        return OPERATIONS;
    }

    /** Recorded exchange counts per {@code METHOD path} key. */
    public static Map<String, Long> exchangesByOperation() {
        Map<String, Long> counts = new LinkedHashMap<>();
        OBSERVED.forEach((key, count) -> counts.put(key, count.get()));
        return counts;
    }

    /** Validated exchanges whose path or method is not in the spec; empty in a healthy suite. */
    public static Set<String> unmatchedExchanges() {
        return new LinkedHashSet<>(UNMATCHED);
    }

    /** The operations with no recorded exchange, in spec order. */
    public static List<Operation> missingOperations() {
        List<Operation> missing = new ArrayList<>();
        for (Operation operation : OPERATIONS) {
            if (!OBSERVED.containsKey(operation.key())) {
                missing.add(operation);
            }
        }
        return missing;
    }

    private static boolean matches(String template, String requestPath) {
        String[] templateSegments = template.split("/", -1);
        String[] requestSegments = requestPath.split("/", -1);
        if (templateSegments.length != requestSegments.length) {
            return false;
        }
        for (int index = 0; index < templateSegments.length; index++) {
            String segment = templateSegments[index];
            boolean pathParameter = segment.startsWith("{") && segment.endsWith("}");
            if (pathParameter) {
                if (requestSegments[index].isEmpty()) {
                    return false;
                }
            } else if (!segment.equals(requestSegments[index])) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<Operation> loadOperations() {
        Map<String, Object> document;
        try (InputStream spec = Files.newInputStream(ContractValidation.specificationPath())) {
            document = new Yaml().load(spec);
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot read the committed contract", failure);
        }
        Map<String, Object> paths = (Map<String, Object>) document.get("paths");
        if (paths == null) {
            throw new IllegalStateException("openapi/ledgerline.yaml has no paths");
        }
        List<Operation> operations = new ArrayList<>();
        paths.forEach((path, rawItem) -> {
            if (!(rawItem instanceof Map<?, ?> item)) {
                return;
            }
            item.forEach((method, rawOperation) -> {
                String verb = String.valueOf(method).toLowerCase(Locale.ROOT);
                if (!HTTP_METHODS.contains(verb) || !(rawOperation instanceof Map<?, ?> operation)) {
                    return;
                }
                Object operationId = operation.get("operationId");
                operations.add(new Operation(verb.toUpperCase(Locale.ROOT), path,
                        operationId == null ? "" : String.valueOf(operationId)));
            });
        });
        operations.sort(Comparator.comparing(Operation::path).thenComparing(Operation::method));
        return List.copyOf(operations);
    }
}
