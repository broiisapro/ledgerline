package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.MERCHANTS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.FeeCalculator;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.sim.TestCardAllowlist;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The confirm flow of FR-1.11/FR-1.12: the two-transaction flow with the external processor call in
 * between (decision K12).
 *
 * <ol>
 *   <li>{@link #begin} validates the test payment method against the processor module's
 *       {@code test-cards.yaml} allowlist, reduces it to brand/last four/expiry, records the
 *       reduced card on the intent, moves the intent to {@code processing} and writes the
 *       {@code processor_attempts} row with the deterministic key {@code <pi_id>:attempt_<n>} —
 *       one transaction.
 *   <li>{@link #charge} runs {@code ProcessorClient.charge} with that key, outside any transaction
 *       (FR-1.19, decision A6).
 *   <li>{@link #finish} records the outcome, and on approval posts the PENDING capture entry
 *       (decision K31: Dr {@code processor_receivable} gross / Cr {@code merchant_balance} net /
 *       Cr {@code fee_revenue} fee), moves the intent with {@code PaymentIntents.transition} and
 *       publishes the matching event — one transaction, which the caller also completes the
 *       idempotency response in.
 * </ol>
 *
 * <p>The processor key is deterministic and never regenerated: a recovery that finds an unknown
 * outcome calls {@code lookup} with the same key, never {@code charge} with a new one (FR-1.14).
 */
@Component
public class PaymentConfirmations {

    /** The allowlist deals exclusively in test cards; this is only a sanity range. */
    private static final Pattern CVC = Pattern.compile("\\d{3,4}");

    /** The documented tokens of the allowlist. */
    private static final List<String> TOKENS = List.of("pm_test_visa", "pm_test_decline_generic",
            "pm_test_decline_insufficient_funds", "pm_test_timeout", "pm_test_dispute");

    private static final String MERCHANT_BALANCE = "merchant_balance";
    private static final String PROCESSOR_RECEIVABLE = "processor_receivable";
    private static final String FEE_REVENUE = "fee_revenue";

    private final DSLContext dsl;
    private final Clock clock;
    private final PaymentIntents intents;
    private final ProcessorAttempts attempts;
    private final MerchantLedgers ledgers;
    private final LedgerAccounts accounts;
    private final ProcessorClient processor;
    private final PaymentsProperties properties;
    private final TestCardAllowlist cards;

    public PaymentConfirmations(DSLContext dsl, Clock clock, PaymentIntents intents,
            ProcessorAttempts attempts, MerchantLedgers ledgers, LedgerAccounts accounts,
            ProcessorClient processor, PaymentsProperties properties) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.attempts = Objects.requireNonNull(attempts, "attempts");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.processor = Objects.requireNonNull(processor, "processor");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.cards = TestCardAllowlist.fromClasspath();
    }

    /**
     * Transaction one: validate and reduce the payment method, record it on the intent, move the
     * intent to {@code processing} and open the processor attempt.
     */
    public ChargeAttempt begin(MerchantId merchant, String intentId,
            ConfirmCommand command) {
        ValidatedCard card = requireCard(command);
        return ledgers.inRetryingTransaction(() -> beginOnce(merchant, intentId, card));
    }

    private ChargeAttempt beginOnce(MerchantId merchant, String intentId,
            ValidatedCard card) {
        PaymentIntent intent = intents.require(merchant, intentId);
        if (intent.state() != PiState.REQUIRES_PAYMENT_METHOD) {
            throw PaymentException.invalidStateTransition(intent.state(),
                    PaymentIntentStateMachine.allowedActions(intent.state()));
        }
        intents.recordPaymentMethod(intentId, card.brand(), card.last4(), card.expMonth(), card.expYear());
        intents.transition(intentId, PiAction.CONFIRM, "api", "Confirmation accepted");
        return openAttempt(merchant, intent, card.processorPaymentMethod());
    }

    /** Opens the processor attempt of a payment in {@code processing}, in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    ChargeAttempt openAttempt(MerchantId merchant, PaymentIntent intent, String paymentMethod) {
        int attemptNo = attempts.nextAttemptNo("payment_intent", intent.id(), "charge");
        String processorKey = intent.id() + ":attempt_" + attemptNo;
        String attemptId = attempts.insertPending("payment_intent", intent.id(), "charge", attemptNo, processorKey);
        return new ChargeAttempt(intent.id(), merchant, intent.amountMinor(), intent.currency(),
                intent.description(), intent.metadata(), processorKey, attemptNo, attemptId, paymentMethod);
    }

    /**
     * The token of an accepted test card. Only the brand and the last four digits are stored, and
     * every allowlisted card has a token with the same two, so a payment that waited for a review
     * can still be charged without its card number ever being kept.
     */
    String tokenFor(String brand, String last4) {
        return TOKENS.stream()
                .filter(token -> cards.find(token)
                        .filter(card -> card.brand().equals(brand) && card.last4().equals(last4))
                        .isPresent())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no test token for " + brand + " " + last4));
    }

    /** The processor call: outside any transaction, with the attempt's deterministic key. */
    public ChargeCall charge(ChargeAttempt attempt) {
        long startedAt = System.nanoTime();
        Map<String, String> metadata = new LinkedHashMap<>(attempt.metadata());
        metadata.put("merchant_ref", attempt.merchant().value());
        ProcessorClient.ChargeOutcome outcome = processor.charge(new ProcessorClient.ChargeRequest(
                attempt.intentId(), attempt.amountMinor(), attempt.currency(), attempt.processorPaymentMethod(),
                attempt.description(), metadata), attempt.processorKey());
        long elapsed = (System.nanoTime() - startedAt) / 1_000_000;
        return new ChargeCall(outcome, (int) Math.min(Integer.MAX_VALUE, elapsed));
    }

    /**
     * Transaction two: record the outcome and, on approval, the capture entry, the transition and
     * the event. Must run inside the caller's transaction, which also stores the idempotency
     * response. When the recovery worker already resolved the attempt (a crash between the charge
     * and this transaction, then a restart), the claim fails and this returns the resolved intent
     * without posting anything.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent finish(ChargeAttempt attempt, ChargeCall call) {
        ChargeCompletion completion = attempt.completion();
        return switch (call.outcome()) {
            case ProcessorClient.ChargeOutcome.Approved approved ->
                    completeApproved(completion, approved.processorRef(), approved.processorFeeMinor(),
                            call.latencyMs(), "api");
            case ProcessorClient.ChargeOutcome.Declined declined ->
                    completeDeclined(completion, declined.declineCode(), call.latencyMs(), "api");
            case ProcessorClient.ChargeOutcome.Unknown unknown ->
                    finishUnknown(completion, unknown.errorClass(), call.latencyMs());
        };
    }

    /**
     * Completes an attempt from the processor's recorded answer (FR-1.14): the recovery worker's
     * path, which shares every line after the claim with the confirm flow. Returns null when the
     * attempt was already completed — the caller must not post anything.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentIntent resolve(ChargeCompletion completion, ProcessorClient.ChargeStatus status) {
        return switch (status.outcome()) {
            case APPROVED -> completeApproved(completion, status.processorRef(), status.processorFeeMinor(), null,
                    "system");
            case DECLINED -> completeDeclined(completion, status.declineCode(), null, "system");
            case PENDING, UNKNOWN -> throw new IllegalStateException(
                    "the recovery worker only resolves approved or declined answers, got " + status.outcome());
        };
    }

    private PaymentIntent completeApproved(ChargeCompletion completion, String processorRef, long processorFee,
            Integer latencyMs, String actor) {
        if (!attempts.claimCompletion(completion.attemptId(), truncatedNow())) {
            return intents.require(completion.merchant(), completion.intentId());
        }
        attempts.recordResolution(completion.attemptId(), "approved", processorRef, processorFee, null, latencyMs);

        Record merchant = dsl.selectFrom(MERCHANTS).where(MERCHANTS.ID.eq(completion.merchant().value())).fetchOne();
        FeeCalculator.Split split = FeeCalculator.split(completion.amountMinor(),
                merchant.get(MERCHANTS.FEE_BPS), merchant.get(MERCHANTS.FIXED_FEE_MINOR));

        Account balance = account(completion.merchant(), MERCHANT_BALANCE, completion.currency());
        Account receivable = account(completion.merchant(), PROCESSOR_RECEIVABLE, completion.currency());
        Account feeRevenue = account(completion.merchant(), FEE_REVENUE, completion.currency());
        EntryRequest capture = new EntryRequest(EntryType.PAYMENT_CAPTURE, "Capture of " + completion.intentId(),
                List.of(
                        new PostingRequest(receivable.id(), completion.amountMinor(), completion.currency(),
                                Layer.PENDING),
                        new PostingRequest(balance.id(), -split.netMinor(), completion.currency(), Layer.PENDING),
                        new PostingRequest(feeRevenue.id(), -split.feeMinor(), completion.currency(), Layer.PENDING)),
                Optional.empty(), Map.of("payment_intent_id", completion.intentId()));
        JournalEntry entry = posted(ledgers.forMerchant(completion.merchant()).post(capture));

        intents.recordChargeApproved(completion.intentId(), split.feeMinor(), completion.amountMinor(),
                entry.id().value());
        return intents.transition(completion.intentId(), PiAction.SUCCEED, actor, "Charge approved");
    }

    private PaymentIntent completeDeclined(ChargeCompletion completion, String declineCode, Integer latencyMs,
            String actor) {
        if (!attempts.claimCompletion(completion.attemptId(), truncatedNow())) {
            return intents.require(completion.merchant(), completion.intentId());
        }
        attempts.recordResolution(completion.attemptId(), "declined", null, null, declineCode, latencyMs);
        intents.recordChargeDeclined(completion.intentId(), declineCode);
        return intents.transition(completion.intentId(), PiAction.FAIL, actor,
                "Charge declined (" + declineCode + ")");
    }

    private PaymentIntent finishUnknown(ChargeCompletion completion, String errorClass, int latencyMs) {
        // the intent stays processing; the recovery worker looks the charge up by the same key with
        // capped exponential backoff and never charges again (FR-1.14)
        Instant now = truncatedNow();
        if (!attempts.recordUnknownIfOpen(completion.attemptId(), latencyMs, errorClass,
                now.plus(properties.recovery().initialBackoff()))) {
            // the worker already resolved the attempt while this request was in flight
            return intents.require(completion.merchant(), completion.intentId());
        }
        return intents.recordChargeUnknown(completion.intentId());
    }

    /**
     * The FR-1.11 card rule, using the simulator's own allowlist: a documented {@code pm_test_*}
     * token, or an allowlisted test PAN with expiry and CVC. Anything else is
     * {@code 400 test_mode_only}; the raw method never leaves this method, and only the reduced
     * card is returned.
     */
    ValidatedCard requireCard(ConfirmCommand command) {
        String method = command.paymentMethod() == null ? "" : command.paymentMethod().trim();
        if (method.isEmpty()) {
            throw PaymentException.invalidRequest("`payment_method` is required.");
        }
        if (method.startsWith("pm_test_")) {
            TestCardAllowlist.Card card = cards.find(method).orElseThrow(PaymentException::testModeOnly);
            return new ValidatedCard(card.brand(), card.last4(),
                    card.expMonth() == null ? defaultTokenExpMonth(command) : card.expMonth(),
                    card.expYear() == null ? defaultTokenExpYear(command) : card.expYear(), method);
        }
        String pan = method.contains("|") ? method : composePan(method, command);
        TestCardAllowlist.Card card = cards.find(pan).orElseThrow(PaymentException::testModeOnly);
        return new ValidatedCard(card.brand(), card.last4(), card.expMonth(), card.expYear(), pan);
    }

    private static String composePan(String method, ConfirmCommand command) {
        if (command.cardExpMonth() == null || command.cardExpYear() == null || command.cardCvc() == null) {
            throw PaymentException.invalidRequest(
                    "card_exp_month, card_exp_year and card_cvc are required when payment_method is a PAN.");
        }
        if (command.cardExpMonth() < 1 || command.cardExpMonth() > 12) {
            throw PaymentException.invalidRequest("card_exp_month must be between 1 and 12.");
        }
        if (command.cardExpYear() < 2000 || command.cardExpYear() > 2100) {
            throw PaymentException.invalidRequest("card_exp_year must be between 2000 and 2100.");
        }
        if (!CVC.matcher(command.cardCvc()).matches()) {
            throw PaymentException.invalidRequest("card_cvc must be three or four digits.");
        }
        return method + "|" + command.cardExpMonth() + "|" + command.cardExpYear() + "|" + command.cardCvc();
    }

    /**
     * A token presents as an unexpired test card; the contract's {@code PaymentMethod} requires an
     * expiry even for a token, so a token payment stores a documented far-future default (the demo
     * example uses 12/2028 for a token-confirmed intent as well). An expiry supplied with the token
     * is honoured when it is valid.
     */
    private static int defaultTokenExpMonth(ConfirmCommand command) {
        return command.cardExpMonth() != null && command.cardExpMonth() >= 1 && command.cardExpMonth() <= 12
                ? command.cardExpMonth()
                : 12;
    }

    private static int defaultTokenExpYear(ConfirmCommand command) {
        return command.cardExpYear() != null && command.cardExpYear() >= 2000 && command.cardExpYear() <= 2100
                ? command.cardExpYear()
                : 2099;
    }

    private Account account(MerchantId merchant, String code, CurrencyCode currency) {
        return accounts.findByCode(merchant, code, currency)
                .orElseThrow(() -> new IllegalStateException(
                        "merchant " + merchant + " has no " + code + " account in " + currency));
    }

    private static JournalEntry posted(PostResult result) {
        if (result instanceof PostResult.Rejected rejected) {
            throw ledgerRejection(rejected);
        }
        return ((PostResult.Posted) result).entry();
    }

    /**
     * A capture must never surface an unexpected ledger rejection as a 500: the funds guard is the
     * contract's {@code 422 insufficient_funds}, and any other rule is a {@code 400 invalid_request}
     * naming the rejection. The guard fix (K37) makes the funds case unreachable from the capture
     * path, but a future entry-shape change must still fail as a problem response.
     */
    static PaymentException ledgerRejection(PostResult.Rejected rejected) {
        return switch (rejected.code()) {
            case INSUFFICIENT_FUNDS -> PaymentException.insufficientFunds();
            default -> PaymentException.invalidRequest("The capture entry was rejected with "
                    + rejected.code() + ": " + rejected.detail());
        };
    }

    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** What the confirm controller passes in from the request body. */
    public record ConfirmCommand(String paymentMethod, Integer cardExpMonth, Integer cardExpYear, String cardCvc) {
    }

    /** Transaction one's result: the intent, its amount, and the deterministic processor key. */
    public record ChargeAttempt(String intentId, MerchantId merchant, long amountMinor,
                                CurrencyCode currency, String description, Map<String, String> metadata,
                                String processorKey, int attemptNo, String attemptId,
                                String processorPaymentMethod) {

        /** The fields completion needs, without the request-scoped card material. */
        ChargeCompletion completion() {
            return new ChargeCompletion(intentId, merchant, amountMinor, currency, attemptId);
        }
    }

    /** What completing an attempt needs, rebuildable from the rows by the recovery worker. */
    public record ChargeCompletion(String intentId, MerchantId merchant, long amountMinor, CurrencyCode currency,
                                   String attemptId) {
    }

    /** The processor's answer and how long the call took. */
    public record ChargeCall(ProcessorClient.ChargeOutcome outcome, int latencyMs) {
    }

    /** A reduced card and the method string the processor is sent (never persisted, never logged). */
    record ValidatedCard(String brand, String last4, int expMonth, int expYear, String processorPaymentMethod) {
    }
}
