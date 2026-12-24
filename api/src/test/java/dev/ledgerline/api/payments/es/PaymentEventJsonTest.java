package dev.ledgerline.api.payments.es;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.ledgerline.api.payments.ReviewStatus;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorOutcome;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.jooq.JSONB;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class PaymentEventJsonTest {

    static Stream<PaymentIntentEvent> events() {
        return Stream.of(
                new PaymentIntentEvent.Created("mch_1", 9_007_199_254_740_993L, CurrencyCode.JPY,
                        "caf\u00e9 \"quoted\" \\ \ud83d\ude00", Map.of("orderId", "7", "Snake_Case", "")),
                new PaymentIntentEvent.Confirmed("visa", "0042", 1, 2099),
                new PaymentIntentEvent.Canceled(),
                new PaymentIntentEvent.HeldForReview(),
                new PaymentIntentEvent.ReviewApproved(),
                new PaymentIntentEvent.ReviewRejected("risk_rejected"),
                new PaymentIntentEvent.Blocked("risk_blocked"),
                new PaymentIntentEvent.ChargeApproved(0, 1_000, "je_1"),
                new PaymentIntentEvent.ChargeDeclined("insufficient_funds"),
                new PaymentIntentEvent.ChargeUnknown(),
                new PaymentIntentEvent.RefundReserved("re_1", 400),
                new PaymentIntentEvent.RefundSucceeded("re_1", false),
                new PaymentIntentEvent.RefundReleased("re_1"),
                new PaymentIntentEvent.DisputeOpened("dsp_1"),
                new PaymentIntentEvent.DisputeWon("dsp_1"),
                new PaymentIntentEvent.DisputeLost("dsp_1"),
                new PaymentIntentEvent.Settled("je_2"),
                new PaymentIntentEvent.Imported(PiState.DISPUTED, "visa", "4242", 12, 2099, "code",
                        ReviewStatus.APPROVED, ProcessorOutcome.APPROVED, 59L, 1_000, 700,
                        PiState.PARTIALLY_REFUNDED, "je_1", "je_2", 11, Map.of("re_1", 300L)),
                new PaymentIntentEvent.Imported(PiState.CANCELED, null, null, null, null, null, null, null, null,
                        0, 0, null, null, null, 1, Map.of()));
    }

    @ParameterizedTest
    @MethodSource("events")
    void everyEventComesBackAsItWasWritten(PaymentIntentEvent event) {
        assertEquals(event, PaymentEventJson.read(PaymentEventJson.type(event), PaymentEventJson.payload(event)));
    }

    @Test
    void everyTypeIsTestedAndHasItsOwnName() {
        Set<Class<?>> tested = new HashSet<>();
        Set<String> names = new HashSet<>();
        events().forEach(event -> {
            tested.add(event.getClass());
            names.add(PaymentEventJson.type(event));
        });

        assertEquals(Set.of(PaymentIntentEvent.class.getPermittedSubclasses()), tested);
        assertEquals(tested.size(), names.size());
    }

    /** Stored payloads can't be changed, so their exact form must not change with the code. */
    @Test
    void aPayloadUsesTheNamesAndValuesOfTheColumns() {
        assertEquals("""
                {"pm_brand":"visa","pm_last4":"0042","pm_exp_month":1,"pm_exp_year":2099}""",
                PaymentEventJson.payload(new PaymentIntentEvent.Confirmed("visa", "0042", 1, 2099)).data());
        assertEquals("""
                {"status":"partially_refunded","review_status":"approved","processor_outcome":"unknown",\
                "amount_captured_minor":5,"amount_refunded_minor":3,"version":4,"open_refunds":{"re_1":2}}""",
                PaymentEventJson.payload(new PaymentIntentEvent.Imported(PiState.PARTIALLY_REFUNDED, null, null, null,
                        null, null, ReviewStatus.APPROVED, ProcessorOutcome.UNKNOWN, null, 5, 3, null, null, null, 4,
                        Map.of("re_1", 2L))).data());
        assertEquals("{}", PaymentEventJson.payload(new PaymentIntentEvent.Canceled()).data());
    }

    @Test
    void aStatusIsWrittenAsItsWireName() {
        for (PiState status : PiState.values()) {
            JSONB payload = PaymentEventJson.payload(new PaymentIntentEvent.Imported(status, null, null, null, null,
                    null, null, null, null, 0, 0, null, null, null, 0, Map.of()));

            assertEquals(true, payload.data().startsWith("{\"status\":\"" + status.wireName() + "\""), payload.data());
        }
    }

    @Test
    void anUnreadablePayloadIsAnErrorAndNotAnOtherState() {
        for (String[] stored : List.of(
                new String[] {"refund_reserved", "{\"refund_id\":\"re_1\"}"},
                new String[] {"refund_reserved", "{\"refund_id\":\"re_1\",\"amount_minor\":null}"},
                new String[] {"refund_reserved", "{\"amount_minor\":5}"},
                new String[] {"refund_succeeded", "{\"refund_id\":\"re_1\"}"},
                new String[] {"settled", "{\"settlement_entry_id\":\"je_1\",\"amount_minor\":5}"},
                new String[] {"imported", "{\"status\":\"paid\",\"amount_captured_minor\":0,"
                        + "\"amount_refunded_minor\":0,\"version\":0}"},
                new String[] {"paid", "{}"})) {
            assertThrows(IllegalStateException.class,
                    () -> PaymentEventJson.read(stored[0], JSONB.valueOf(stored[1])), () -> stored[0] + stored[1]);
        }
    }
}
