package dev.ledgerline.api.ledger;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * How concurrent ledger writes to the same accounts are kept apart, chosen with
 * {@code ledgerline.ledger.concurrency}. All three keep the same promise: a write decides on
 * balances that are still true when it commits, so no account is overdrawn by two writers that
 * each saw enough money. They differ in who pays for a collision.
 */
public enum ConcurrencyStrategy {

    /**
     * The default. Balances are read without a lock, and the update only applies while the row
     * still has the {@code version} that was read. The writer that loses retries.
     */
    OPTIMISTIC,

    /**
     * Transactions run at {@code SERIALIZABLE} and PostgreSQL looks for the conflict. The writer it
     * cancels, with SQLSTATE {@code 40001} on a statement or on the commit, retries.
     */
    SERIALIZABLE,

    /**
     * Balance rows are locked with {@code FOR UPDATE} when they are read, in ascending account
     * order, at {@code READ COMMITTED}. A second writer waits and then reads the new balance, so
     * it has nothing to retry.
     */
    PESSIMISTIC;

    /** The strategy with this name, in any letter case. */
    static ConcurrencyStrategy parse(String name) {
        return Arrays.stream(values())
                .filter(strategy -> strategy.name().equalsIgnoreCase(name.strip()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown ledgerline.ledger.concurrency '" + name
                        + "'; use one of " + Arrays.stream(values())
                        .map(strategy -> strategy.name().toLowerCase(Locale.ROOT))
                        .collect(Collectors.joining(", "))));
    }

    /** The template that opens transactions the way this strategy needs them. */
    TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        if (this == SERIALIZABLE) {
            template.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        }
        return template;
    }

    /**
     * Refuses to write in a transaction that can't protect the write. The isolation level is fixed
     * by a transaction's first statement, so a caller that opened a weaker one can't be helped
     * here, and PostgreSQL only detects conflicts between transactions that are all serializable.
     */
    void requireSuitableTransaction() {
        if (this != SERIALIZABLE) {
            return;
        }
        Integer isolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
        if (isolation == null || isolation != TransactionDefinition.ISOLATION_SERIALIZABLE) {
            throw new IllegalStateException("the serializable strategy needs a serializable transaction; "
                    + "open it with TransactionHelper");
        }
    }
}
