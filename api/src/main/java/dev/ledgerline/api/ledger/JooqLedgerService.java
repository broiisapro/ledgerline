package dev.ledgerline.api.ledger;

import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryQuery;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.IntegrityReport;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.TrialBalance;
import java.time.Instant;
import java.util.Optional;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

/**
 * The Postgres implementation of the {@link LedgerService} port, backed by the committed jOOQ
 * classes. Every method is a stub: the ledger engine (workstream A, Epic 01) implements them with
 * optimistic concurrency on {@code account_balances}, the deferred balance trigger as the second
 * line of defence and the append-only writer.
 *
 * <p>It is a bean from the first commit so the rest of the application can depend on the port
 * rather than on an implementation detail.
 */
@Component
public class JooqLedgerService implements LedgerService {

    private final DSLContext dsl;
    private final LedgerWriter writer;

    public JooqLedgerService(DSLContext dsl, LedgerWriter writer) {
        this.dsl = dsl;
        this.writer = writer;
    }

    @Override
    public Account createAccount(NewAccount req) {
        throw new UnsupportedOperationException("createAccount lands with the ledger engine (Epic 01)");
    }

    @Override
    public PostResult post(EntryRequest req) {
        throw new UnsupportedOperationException("post lands with the ledger engine (Epic 01)");
    }

    @Override
    public PostResult reverse(EntryId id, String reason) {
        throw new UnsupportedOperationException("reverse lands with the ledger engine (Epic 01)");
    }

    @Override
    public Balances balances(AccountId id) {
        throw new UnsupportedOperationException("balances lands with the ledger engine (Epic 01)");
    }

    @Override
    public Balances balancesAsOf(AccountId id, Instant asOf) {
        throw new UnsupportedOperationException("balancesAsOf lands with the ledger engine (Epic 02)");
    }

    @Override
    public TrialBalance trialBalance(Optional<Instant> asOf) {
        throw new UnsupportedOperationException("trialBalance lands with the ledger engine (Epic 01)");
    }

    @Override
    public Page<JournalEntry> entries(EntryQuery q, Cursor c) {
        throw new UnsupportedOperationException("entries lands with the ledger engine (Epic 01)");
    }

    @Override
    public IntegrityReport verifyIntegrity() {
        throw new UnsupportedOperationException("verifyIntegrity lands with the ledger engine (Epic 02)");
    }
}
