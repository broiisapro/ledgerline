package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.sim.EngineFixtures.SEED;
import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.sim.ProcessorEngine.ChargeRequest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

/**
 * FR-1.23: business dates are UTC 00:00–24:00. A charge late in the Toronto evening belongs to the
 * next UTC date, and the simulator must agree with the ledger about that (the sim side of the
 * settlement-cutoff proof).
 */
class SettlementCutoffTest {

    @Test
    void aChargeAt2330TorontoLandsInTheNextUtcBusinessDate() {
        Instant torontoLateEvening = Instant.parse("2026-10-17T03:30:00Z");
        assertThat(torontoLateEvening.atZone(ZoneId.of("America/Toronto")).toLocalDate())
                .isEqualTo(LocalDate.of(2026, 10, 16));

        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED),
                SimClock.at(torontoLateEvening));
        ProcessorEngine.Result charge = engine.charge(ChargeRequest.of("cutoff", 1_000, CAD, "pm_test_visa"));

        String previousUtcDate = engine.settlementCsv(LocalDate.of(2026, 10, 16));
        String nextUtcDate = engine.settlementCsv(LocalDate.of(2026, 10, 17));

        assertThat(previousUtcDate.lines()).hasSize(1);
        assertThat(nextUtcDate).contains("2026-10-17,CHARGE," + charge.processorRef() + ",cutoff,,,CAD,1000,30,970,"
                + "2026-10-17T03:30:00Z");
    }
}
