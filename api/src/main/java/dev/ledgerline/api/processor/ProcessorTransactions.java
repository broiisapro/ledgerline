package dev.ledgerline.api.processor;

import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * FR-1.19 and decision A6: a processor call must never run inside a database transaction, because a
 * network round trip inside a transaction holds locks and connection-pool slots for as long as the
 * other side takes. Both adapters call this at the top of every method, and a test pins it.
 */
final class ProcessorTransactions {

    private ProcessorTransactions() {
    }

    static void ensureNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "processor calls must run outside any database transaction (FR-1.19, decision A6)");
        }
    }
}
