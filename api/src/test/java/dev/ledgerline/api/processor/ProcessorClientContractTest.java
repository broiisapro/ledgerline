package dev.ledgerline.api.processor;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.api.processor.ProcessorClient.ChargeOutcome;
import dev.ledgerline.api.processor.ProcessorClient.ChargeRequest;
import dev.ledgerline.api.processor.ProcessorClient.ChargeStatus;
import dev.ledgerline.api.processor.ProcessorClient.EventPage;
import dev.ledgerline.api.processor.ProcessorClient.PayoutOutcome;
import dev.ledgerline.api.processor.ProcessorClient.PayoutRequest;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorOutcome;
import dev.ledgerline.api.processor.ProcessorClient.RefundOutcome;
import dev.ledgerline.api.processor.ProcessorClient.SettlementFile;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The contract every {@link ProcessorClient} adapter must satisfy, run against both the embedded and
 * the HTTP adapter. It covers the outcome mapping (approved, declined, unknown), FR-1.14's
 * timeout-then-lookup recovery, idempotent replays, the event feed, the settlement file with its
 * hash, and the FR-1.19 guard that no processor call runs inside a database transaction.
 *
 * <p>The simulator is deterministic and pinned to 2026-10-17T12:00:00Z in both modes, so dates and
 * outcomes are the same everywhere.
 */
abstract class ProcessorClientContractTest {

    static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 10, 17);

    private final AtomicInteger keys = new AtomicInteger();

    /** The adapter under test. */
    protected abstract ProcessorClient client();

    /** Moves the simulator's clock forward; both modes run the same engine behind the port. */
    protected abstract void advanceClock(Duration amount);

    protected final String key(String name) {
        return name + "-" + keys.incrementAndGet();
    }

    @Test
    void anApprovedChargeMapsToApprovedWithTheRailsFeeAndIsFoundByLookup() {
        String idempotencyKey = key("charge");
        ChargeOutcome outcome = client().charge(new ChargeRequest("pi_1", 10_000, CAD, "pm_test_visa",
                "Order #1", Map.of("merchant_ref", "mch_1")), idempotencyKey);

        assertThat(outcome).isInstanceOfSatisfying(ChargeOutcome.Approved.class, approved -> {
            assertThat(approved.processorRef()).startsWith("ch_");
            assertThat(approved.processorFeeMinor()).isEqualTo(30);
        });

        ChargeStatus status = client().lookup(idempotencyKey).orElseThrow();
        assertThat(status.outcome()).isEqualTo(ProcessorOutcome.APPROVED);
        assertThat(status.processorRef()).isEqualTo(((ChargeOutcome.Approved) outcome).processorRef());
        assertThat(status.processorFeeMinor()).isEqualTo(30);
        assertThat(status.declineCode()).isNull();
    }

    @Test
    void declineCardsMapToDeclinedWithTheirDocumentedCode() {
        assertThat(client().charge(new ChargeRequest("pi_d", 1_000, CAD, "pm_test_decline_generic",
                null, Map.of()), key("decline")))
                .isInstanceOfSatisfying(ChargeOutcome.Declined.class, declined ->
                        assertThat(declined.declineCode()).isEqualTo("card_declined"));
        assertThat(client().charge(new ChargeRequest("pi_f", 1_000, CAD, "pm_test_decline_insufficient_funds",
                null, Map.of()), key("decline-funds")))
                .isInstanceOfSatisfying(ChargeOutcome.Declined.class, declined ->
                        assertThat(declined.declineCode()).isEqualTo("insufficient_funds"));
    }

    @Test
    void aNonAllowlistedCardMapsToDeclinedTestModeOnly() {
        assertThat(client().charge(new ChargeRequest("pi_x", 1_000, CAD, "5555555555554444",
                null, Map.of()), key("test-mode")))
                .isInstanceOfSatisfying(ChargeOutcome.Declined.class, declined ->
                        assertThat(declined.declineCode()).isEqualTo("test_mode_only"));
    }

    @Test
    void aTimeoutMapsToUnknownAndLookupResolvesItWithoutASecondCharge() {
        String idempotencyKey = key("timeout");
        ChargeRequest request = new ChargeRequest("pi_t", 900, CAD, "pm_test_timeout", null, Map.of());

        ChargeOutcome outcome = client().charge(request, idempotencyKey);
        assertThat(outcome).isInstanceOf(ChargeOutcome.Unknown.class);

        ChargeStatus status = client().lookup(idempotencyKey).orElseThrow();
        assertThat(status.outcome()).isEqualTo(ProcessorOutcome.APPROVED);
        assertThat(status.processorRef()).startsWith("ch_");

        ChargeOutcome replay = client().charge(request, idempotencyKey);
        assertThat(replay).isInstanceOfSatisfying(ChargeOutcome.Approved.class, approved ->
                assertThat(approved.processorRef()).isEqualTo(status.processorRef()));
    }

    @Test
    void refundsMapAndReplay() {
        ChargeOutcome.Approved charge = (ChargeOutcome.Approved) client().charge(
                new ChargeRequest("pi_r", 5_000, CAD, "pm_test_visa", null, Map.of()), key("refund-charge"));
        String idempotencyKey = key("refund");

        RefundOutcome refund = client().refund(charge.processorRef(), 2_000, CAD, idempotencyKey);
        assertThat(refund).isInstanceOfSatisfying(RefundOutcome.Approved.class, approved -> {
            assertThat(approved.processorRef()).startsWith("rf_");
            assertThat(approved.processorFeeMinor()).isZero();
        });

        RefundOutcome replay = client().refund(charge.processorRef(), 2_000, CAD, idempotencyKey);
        assertThat(((RefundOutcome.Approved) replay).processorRef())
                .isEqualTo(((RefundOutcome.Approved) refund).processorRef());

        assertThat(client().refund("ch_missing", 100, CAD, key("refund-missing")))
                .isInstanceOfSatisfying(RefundOutcome.Declined.class, declined ->
                        assertThat(declined.declineCode()).isEqualTo("charge_not_found"));
    }

    @Test
    void aPayoutIsUnknownWhilePendingAndPaidOnceTheClockPassesTheDelay() {
        String idempotencyKey = key("payout");
        PayoutRequest request = new PayoutRequest("po_1", 5_000, CAD, "mch_1", "weekly payout");

        assertThat(client().payout(request, idempotencyKey)).isInstanceOf(PayoutOutcome.Unknown.class);

        advanceClock(Duration.ofSeconds(1));

        assertThat(client().payout(request, idempotencyKey))
                .isInstanceOfSatisfying(PayoutOutcome.Paid.class, paid ->
                        assertThat(paid.processorRef()).startsWith("bank_"));
    }

    @Test
    void theEventFeedMapsDisputesAndPagesByCursor() {
        client().charge(new ChargeRequest("pi_evt", 7_500, CAD, "pm_test_dispute", null, Map.of()),
                key("dispute"));

        advanceClock(Duration.ofSeconds(1));

        EventPage page = client().events(null, 100);
        assertThat(page.events()).extracting(ProcessorEvent::type).contains("dispute.opened");
        assertThat(page.events()).anySatisfy(event ->
                assertThat(event.type()).isIn("dispute.won", "dispute.lost"));
        ProcessorEvent opened = page.events().stream()
                .filter(event -> event.type().equals("dispute.opened"))
                .findFirst()
                .orElseThrow();
        assertThat(opened.id()).startsWith("evt_");
        assertThat(opened.occurredAt()).isNotNull();
        assertThat(opened.data()).containsKeys("charge_ref", "processor_ref", "amount_minor", "currency");

        EventPage firstPage = client().events(null, 1);
        assertThat(firstPage.events()).hasSize(1);
        assertThat(firstPage.nextCursor()).isNotBlank();
        assertThat(client().events(firstPage.nextCursor(), 100).events()).isNotEmpty();
    }

    @Test
    void theSettlementFileParsesIntoRecordsWithTheRawBytesHash() {
        String idempotencyKey = key("settlement");
        ChargeOutcome.Approved charge = (ChargeOutcome.Approved) client().charge(
                new ChargeRequest("pi_csv", 10_000, CAD, "pm_test_visa", null, Map.of("merchant_ref", "mch_1")),
                idempotencyKey);

        SettlementFile file = client().settlement(BUSINESS_DATE);

        assertThat(file.businessDateUtc()).isEqualTo(BUSINESS_DATE);
        assertThat(file.sha256()).matches("[0-9a-f]{64}");
        assertThat(file.records()).anySatisfy(record -> {
            assertThat(record.recordType()).isEqualTo("CHARGE");
            assertThat(record.processorRef()).isEqualTo(charge.processorRef());
            assertThat(record.idempotencyKey()).isEqualTo(idempotencyKey);
            assertThat(record.ledgerlineObjectId()).isEqualTo("pi_csv");
            assertThat(record.merchantRef()).isEqualTo("mch_1");
            assertThat(record.currency()).isEqualTo(CAD);
            assertThat(record.grossMinor()).isEqualTo(10_000);
            assertThat(record.processorFeeMinor()).isEqualTo(30);
            assertThat(record.netMinor()).isEqualTo(9_970);
            assertThat(record.occurredAt()).isNotNull();
        });
    }

    @Test
    void everyCallRefusesToRunInsideADatabaseTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> client().charge(new ChargeRequest("pi_tx", 100, CAD, "pm_test_visa",
                    null, Map.of()), key("tx")))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client().refund("ch_x", 100, CAD, key("tx")))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client().lookup(key("tx")))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client().payout(new PayoutRequest("po_tx", 100, CAD, "mch_1", null),
                    key("tx")))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client().events(null, 10))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client().settlement(BUSINESS_DATE))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
}
