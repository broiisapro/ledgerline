package dev.ledgerline.api.property;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.fixtures.gen.InMemoryLedgerUnderTest;
import dev.ledgerline.core.fixtures.gen.LedgerUnderTest;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The FR-1.25 Postgres tier: one fresh merchant per scenario, a Postgres-backed
 * {@link LedgerService} bound to it, and an in-memory reference ledger the session feeds the same
 * operations to (the differential check).
 *
 * <p>A scenario cannot share a merchant with its neighbours: the session's model starts empty,
 * while {@code entries()}, {@code trialBalance()} and {@code verifyIntegrity()} read everything the
 * tenant owns, and the journal is append-only so nothing can be cleared between scenarios. A fresh
 * merchant per scenario is the cheap way to get a blank ledger; its row is inserted directly (the
 * same shortcut {@code TransferRaceIT} uses), because the scenario creates every account it uses
 * and therefore needs no chart-of-accounts listener.
 */
final class JooqLedgerUnderTest implements LedgerUnderTest {

    private final LedgerService ledger;
    private final InMemoryLedgerUnderTest reference;

    private JooqLedgerUnderTest(LedgerService ledger, InMemoryLedgerUnderTest reference) {
        this.ledger = ledger;
        this.reference = reference;
    }

    /** A fresh Postgres ledger for one scenario, with a fresh in-memory reference beside it. */
    static JooqLedgerUnderTest create(MerchantLedgers ledgers, IdGenerator ids, JdbcTemplate jdbc, Instant start) {
        Objects.requireNonNull(ledgers, "ledgers");
        MerchantId merchant = ids.merchantId();
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(),
                "property " + merchant.value());
        return new JooqLedgerUnderTest(ledgers.forMerchant(merchant), new InMemoryLedgerUnderTest(start));
    }

    @Override
    public LedgerService ledger() {
        return ledger;
    }

    @Override
    public Optional<LedgerService> reference() {
        return Optional.of(reference.ledger());
    }
}
