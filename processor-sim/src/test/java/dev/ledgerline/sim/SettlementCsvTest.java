package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.core.CurrencyCode.JPY;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** FR-1.23: the settlement CSV is byte-exact, RFC 4180 quoted and UTC. */
class SettlementCsvTest {

    private static final LocalDate DATE = LocalDate.of(2026, 10, 16);

    @Test
    void theHeaderIsByteExact() {
        assertThat(SettlementCsv.write(DATE, List.of()))
                .isEqualTo("settlement_date,record_type,processor_ref,idempotency_key,ledgerline_object_id,"
                        + "merchant_ref,currency,gross_minor,processor_fee_minor,net_minor,occurred_at\r\n");
    }

    @Test
    void commasAndQuotesInMerchantReferencesAreQuotedPerRfc4180() {
        SettlementRow row = SettlementRow.of("CHARGE", "ch_1", "pi_1:attempt_1", "pi_1",
                "Acme, Inc. \"The Best\"", CAD, 10_000, 30, Instant.parse("2026-10-16T19:44:02Z"));

        String csv = SettlementCsv.write(DATE, List.of(row));

        assertThat(csv).contains(",CHARGE,ch_1,pi_1:attempt_1,pi_1,\"Acme, Inc. \"\"The Best\"\"\",CAD,"
                + "10000,30,9970,2026-10-16T19:44:02Z\r\n");
    }

    @Test
    void newlinesAndEmptyFieldsAreHandled() {
        SettlementRow row = SettlementRow.of("REFUND", "rf_1", "k", null, "line\nbreak", CAD, -100, 0,
                Instant.parse("2026-10-16T19:44:02Z"));

        String csv = SettlementCsv.write(DATE, List.of(row));

        assertThat(csv).contains(",REFUND,rf_1,k,,\"line\nbreak\",CAD,-100,0,-100,");
    }

    @Test
    void theOccurredAtColumnIsRfc3339UtcAndTheDateColumnIsTheBusinessDate() {
        SettlementRow row = SettlementRow.of("PAYOUT", "bank_1", "po_1:attempt_1", "po_1", "mch_1", JPY,
                250, 0, Instant.parse("2026-10-16T23:59:59.500Z"));

        String csv = SettlementCsv.write(DATE, List.of(row));

        assertThat(csv).endsWith("2026-10-16,PAYOUT,bank_1,po_1:attempt_1,po_1,mch_1,JPY,250,0,250,"
                + "2026-10-16T23:59:59.500Z\r\n");
    }

    @Test
    void theNetColumnIsWrittenAsHandedIn() {
        SettlementRow row = new SettlementRow("CHARGE", "ch_1", "k", "pi_1", null, CAD, 1_000, 30, 999,
                Instant.parse("2026-10-16T10:00:00Z"));

        assertThat(SettlementCsv.write(DATE, List.of(row))).contains(",CAD,1000,30,999,");
    }
}
