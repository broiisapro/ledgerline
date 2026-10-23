package dev.ledgerline.api.support;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The template matcher behind the coverage registry: a concrete request path must map to exactly
 * one documented operation, or the registry would silently credit the wrong endpoint.
 */
class ContractCoverageTest {

    @Test
    void aPathVariableMatchesOneConcreteSegment() {
        assertTrue(ContractCoverage.matches("/v1/ledger/accounts/{id}", "/v1/ledger/accounts/acct_abc"));
        assertTrue(ContractCoverage.matches("/v1/reconciliation/runs/{id}/breaks.csv",
                "/v1/reconciliation/runs/rr_abc/breaks.csv"));
    }

    @Test
    void aLiteralPathMatchesOnlyItself() {
        assertTrue(ContractCoverage.matches("/v1/ledger/accounts", "/v1/ledger/accounts"));
        assertFalse(ContractCoverage.matches("/v1/ledger/accounts", "/v1/ledger/accounts/acct_abc"));
        assertFalse(ContractCoverage.matches("/v1/ledger/accounts/{id}", "/v1/ledger/accounts"));
        assertFalse(ContractCoverage.matches("/v1/ledger/accounts/{id}", "/v1/ledger/entries/acct_abc"));
    }

    @Test
    void anEmptyPathSegmentNeverMatchesAPathVariable() {
        assertFalse(ContractCoverage.matches("/v1/ledger/accounts/{id}", "/v1/ledger/accounts/"));
    }
}
