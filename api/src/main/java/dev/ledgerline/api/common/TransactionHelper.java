package dev.ledgerline.api.common;

import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a unit of work in one database transaction, which is the boundary FR-1.17 draws around a
 * business effect: the entry, the postings, the projection updates, the outbox row and the stored
 * idempotency response either all commit or none do (FR-1.19).
 *
 * <p>Nothing that talks to the outside world (processor, bank rail, webhook) may run inside it.
 */
@Component
public class TransactionHelper {

    private final TransactionTemplate transactions;

    public TransactionHelper(TransactionTemplate transactions) {
        this.transactions = transactions;
    }

    /** Runs {@code work} in a transaction and returns its result. */
    public <T> T inTransaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    /** Runs {@code work} in a transaction. */
    public void inTransaction(Runnable work) {
        transactions.executeWithoutResult(status -> work.run());
    }
}
