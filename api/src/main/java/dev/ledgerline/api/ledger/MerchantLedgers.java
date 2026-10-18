package dev.ledgerline.api.ledger;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.LedgerService;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Binds the tenant-agnostic {@link JooqLedgerService} to a merchant (decision K10): the API's
 * per-request code asks for {@code forMerchant(currentMerchant)} and gets a {@link LedgerService}
 * in which every account reference is checked against that merchant. A posting that names another
 * merchant's account is reported as {@code UNKNOWN_ACCOUNT} (HTTP 404, never 403), and
 * {@code journal_entries.merchant_id} is stamped on everything written.
 *
 * <p>{@link #inRetryingTransaction(Supplier)} is the ready-made boundary for a caller that owns a
 * multi-step transaction (payments writing an intent, a ledger entry and an outbox row in one
 * commit): the work runs in one transaction and the whole transaction is retried by the shared
 * {@link ConcurrencyRetryPolicy} on a concurrency conflict.
 */
@Component
public class MerchantLedgers {

    private final JooqLedgerService engine;
    private final ConcurrencyRetryPolicy retryPolicy;
    private final TransactionHelper transactions;

    public MerchantLedgers(JooqLedgerService engine, ConcurrencyRetryPolicy retryPolicy, TransactionHelper transactions) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
    }

    /** The ledger of one merchant: every account it reads or writes must belong to that merchant. */
    public LedgerService forMerchant(MerchantId merchant) {
        return engine.forMerchant(Objects.requireNonNull(merchant, "merchant"));
    }

    /**
     * The scoped engine itself, for the ledger operations the frozen port does not carry (holds,
     * issue #26). Same merchant scoping as {@link #forMerchant(MerchantId)}.
     */
    public JooqLedgerService engineForMerchant(MerchantId merchant) {
        return engine.forMerchant(Objects.requireNonNull(merchant, "merchant"));
    }

    /**
     * Runs {@code work} in one transaction, retrying the whole transaction on a concurrency
     * conflict. The caller must not already be inside a transaction: this method owns the boundary
     * (FR-1.17, decision K12).
     */
    public <T> T inRetryingTransaction(Supplier<T> work) {
        Objects.requireNonNull(work, "work");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("inRetryingTransaction owns its transaction boundary; "
                    + "inside a caller's transaction the owner must retry instead");
        }
        return retryPolicy.retry(() -> transactions.inTransaction(work));
    }
}
