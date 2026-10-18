package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.LedgerService;

/**
 * The ledger one property scenario runs against. The abstraction exists so the same command
 * sequences can run against the in-memory reference model (this wave) and the Postgres-backed
 * ledger (Wave 2), which also feeds every operation to an in-memory reference for the differential
 * check. A fresh instance is created for every scenario.
 */
public interface LedgerUnderTest extends AutoCloseable {

    LedgerService ledger();

    @Override
    default void close() {
    }
}
