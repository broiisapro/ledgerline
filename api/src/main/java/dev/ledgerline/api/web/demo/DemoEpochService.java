package dev.ledgerline.api.web.demo;

import static dev.ledgerline.db.jooq.Tables.USERS;

import dev.ledgerline.api.auth.AccountDirectory;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.auth.UserAccount;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.PaymentConfirmations;
import dev.ledgerline.api.payments.PaymentIntent;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.core.CurrencyCode;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Demo merchant epochs (PRD section 14, issue #133). Because the journal is append-only, "reset
 * demo data" can never delete or update a ledger row: it creates a new merchant with its own chart
 * of accounts, deterministic seed payments and a new user, and moves the canonical demo login to
 * that user. Every older epoch stays in the database, and its journal entries remain auditable.
 *
 * <p>Pointing the login at the new epoch is a single {@code UPDATE users SET email = …} on the
 * <em>previous</em> demo user, not on any ledger table: it is retired to
 * {@code demo+retired-<user id>@ledgerline.test} while the new user takes the canonical address.
 * Login resolves by email, so no auth code changes.
 *
 * <p>Rotation runs in one transaction under a Postgres advisory lock, so two concurrent resets
 * cannot both claim the canonical email. The epoch also registers its embedded webhook sink
 * endpoint in that transaction (issue #158), so the hosted demo shows signed deliveries with no
 * setup. Seeding runs after that transaction commits because the confirm flow calls the processor
 * outside a transaction (decision A6); if a seed call fails the epoch exists but is visibly
 * incomplete, and a retry creates another epoch rather than leaving a half-written one silently
 * marked ready.
 */
public class DemoEpochService {

    private static final Logger LOG = LoggerFactory.getLogger(DemoEpochService.class);

    /** Fixed so every Ledgerline instance and test serializes epoch rotation the same way. */
    private static final long ROTATION_LOCK_KEY = 8_119_201L;

    private static final String MERCHANT_NAME = "Ledgerline Demo";

    /**
     * The deterministic demo slice: three approved charges across the three currencies and one
     * declined charge, always in this order with these amounts and test tokens. Full-volume demo
     * data (hundreds of payments, refunds, disputes, payouts, reconciliation runs) comes from the
     * seed script; a reset keeps the epoch small enough to happen inside one HTTP request.
     */
    private static final List<SeedPayment> SEED_PAYMENTS = List.of(
            new SeedPayment(12_500, CurrencyCode.CAD, "pm_test_visa"),
            new SeedPayment(4_200, CurrencyCode.USD, "pm_test_visa"),
            new SeedPayment(8_000, CurrencyCode.EUR, "pm_test_visa"),
            new SeedPayment(2_500, CurrencyCode.CAD, "pm_test_decline_insufficient_funds"));

    private final DSLContext dsl;
    private final MerchantProvisioner provisioner;
    private final AccountDirectory directory;
    private final PaymentIntents intents;
    private final PaymentConfirmations confirmations;
    private final MerchantLedgers ledgers;
    private final TransactionHelper transactions;
    private final DemoProperties properties;
    private final DemoWebhookRegistrar webhooks;

    DemoEpochService(DSLContext dsl, MerchantProvisioner provisioner, AccountDirectory directory,
            PaymentIntents intents, PaymentConfirmations confirmations, MerchantLedgers ledgers,
            TransactionHelper transactions, DemoProperties properties, DemoWebhookRegistrar webhooks) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.provisioner = Objects.requireNonNull(provisioner, "provisioner");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.confirmations = Objects.requireNonNull(confirmations, "confirmations");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.webhooks = Objects.requireNonNull(webhooks, "webhooks");
    }

    /** Creates one epoch and seeds it; the answer points at the new merchant and user. */
    public ResetResult reset() {
        Epoch epoch = transactions.inTransaction(this::rotate);
        int seeded = seedPayments(epoch.merchant());
        LOG.info("demo epoch created merchant_id={} previous_merchant_id={} seeded_payment_intents={}",
                epoch.merchant().value(),
                epoch.previousMerchant() == null ? "none" : epoch.previousMerchant().value(),
                seeded);
        return new ResetResult(epoch.merchant(), epoch.previousMerchant(), properties.email(), epoch.userId(), seeded);
    }

    /**
     * Creates the first epoch when none exists, and does nothing otherwise. Used by the optional
     * startup initializer of the hosted demo, where no seed script runs; compose keeps it off so
     * the full seed owns the first epoch.
     */
    public Optional<ResetResult> ensureEpoch() {
        if (directory.findByEmail(properties.email()).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(reset());
    }

    private Epoch rotate() {
        // one rotation at a time, even if two dashboard tabs press the button together
        dsl.execute("SELECT pg_advisory_xact_lock(" + ROTATION_LOCK_KEY + ")");

        Optional<UserAccount> previousUser = directory.findByEmail(properties.email());
        MerchantId previousMerchant = previousUser.map(UserAccount::merchantId).orElse(null);
        previousUser.ifPresent(user -> dsl.update(USERS)
                .set(USERS.EMAIL, retiredEmail(user))
                .where(USERS.ID.eq(user.id()))
                .execute());

        MerchantId merchant = provisioner.create(MERCHANT_NAME, properties.email(), properties.password(),
                List.of(CurrencyCode.CAD, CurrencyCode.USD, CurrencyCode.EUR));
        UserAccount user = directory.findByEmail(properties.email())
                .orElseThrow(() -> new IllegalStateException("the demo merchant was provisioned without its user"));
        // the epoch's embedded sink endpoint commits with the epoch (issue #158): a failed rotation
        // leaves neither half behind, and the seeded payments below already have somewhere to land
        webhooks.register(merchant);
        return new Epoch(merchant, previousMerchant, user.id());
    }

    private int seedPayments(MerchantId merchant) {
        int seeded = 0;
        for (SeedPayment payment : SEED_PAYMENTS) {
            seeded++;
            PaymentIntent intent = intents.create(merchant, payment.amountMinor(), payment.currency(),
                    "Demo seed payment " + seeded + " of " + SEED_PAYMENTS.size(),
                    Map.of("demo_epoch", merchant.value()));
            PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant, intent.id(),
                    new PaymentConfirmations.ConfirmCommand(payment.token(), null, null, null));
            PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
            ledgers.inRetryingTransaction(() -> confirmations.finish(attempt, call));
        }
        return seeded;
    }

    private static String retiredEmail(UserAccount user) {
        return "demo+retired-" + user.id() + "@ledgerline.test";
    }

    private record Epoch(MerchantId merchant, MerchantId previousMerchant, String userId) {
    }

    private record SeedPayment(long amountMinor, CurrencyCode currency, String token) {
    }

    /**
     * What the reset produced: the new merchant, the one it replaced (null on the first reset),
     * the login email it now answers to, the new user behind that login and the seeded count.
     */
    public record ResetResult(MerchantId merchantId, MerchantId previousMerchantId, String email, String userId,
            int seededPaymentIntents) {
    }
}
