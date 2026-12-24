package dev.ledgerline.api.processor;

import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * A call to the card processor or the bank rail must never run inside a database transaction, because a
 * network round trip inside a transaction holds locks and connection-pool slots for as long as the
 * other side takes. Every adapter calls this at the top of every method, and a test pins it.
 */
public final class ProcessorTransactions {

    private ProcessorTransactions() {
    }

    public static void ensureNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "processor and rail calls must run outside any database transaction");
        }
    }
}
