package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.support.ContractCoverage;
import dev.ledgerline.api.support.ContractCoverage.Operation;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * Contract coverage: every operation in {@code openapi/ledgerline.yaml} must have at least one
 * integration-test exchange that {@code ContractValidation.valid()} accepted. The matcher records
 * each validated exchange, so this test reads what the rest of the suite actually did instead of a
 * hand-maintained list.
 *
 * <p>{@link Order} places it after every other integration test class, and the source set's
 * {@code junit-platform.properties} enables {@code ClassOrderer.OrderAnnotation}; the integration
 * tests run in one JVM, so the recorded exchanges are visible here. The table it prints is the
 * coverage report: one line per operation with its validated exchange count.
 */
@Order(Integer.MAX_VALUE)
class ContractCoverageIT {

    @Test
    void everyDocumentedOperationHasAContractValidatedExchange() {
        List<Operation> operations = ContractCoverage.operations();
        Map<String, Long> exchanges = ContractCoverage.exchangesByOperation();
        List<Operation> missing = ContractCoverage.missingOperations();

        long total = exchanges.values().stream().mapToLong(Long::longValue).sum();
        System.out.printf(Locale.ROOT, "CONTRACT COVERAGE: %d/%d operations, %d validated exchanges%n",
                operations.size() - missing.size(), operations.size(), total);
        for (Operation operation : operations) {
            long count = exchanges.getOrDefault(operation.key(), 0L);
            System.out.printf(Locale.ROOT, "  %-6s %-55s %-26s x%d%n",
                    operation.method(), operation.path(), operation.operationId(), count);
        }

        assertTrue(ContractCoverage.unmatchedExchanges().isEmpty(),
                "a contract-validated exchange matched no documented operation, so the spec and the "
                        + "coverage registry disagree: " + ContractCoverage.unmatchedExchanges());
        assertTrue(missing.isEmpty(),
                "these operations have no contract-validated exchange; add an integration test that "
                        + "calls ContractValidation.valid() for each: "
                        + missing.stream().map(Operation::key).toList());
    }
}
