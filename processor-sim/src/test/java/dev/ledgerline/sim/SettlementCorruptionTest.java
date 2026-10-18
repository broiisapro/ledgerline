package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.sim.EngineFixtures.SEED;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * FR-1.13: settlement corruption (drop, duplicate, amount skew) is per business date and
 * reproducible from the seed, so {@code smoke.sh --inject-breaks} gets the same broken file twice.
 */
class SettlementCorruptionTest {

    private static final LocalDate DATE = LocalDate.of(2026, 10, 16);

    private final List<SettlementRow> rows = rows();

    @Test
    void cleanFaultsChangeNothing() {
        assertThat(SettlementCorruption.apply(DATE, rows, FaultInjection.clean(SEED))).isEqualTo(rows);
    }

    @Test
    void aDropProbabilityOfOneRemovesEveryRecord() {
        FaultInjection faults = new FaultInjection(0, 0, 0, 0, 0, 1.0, 0, 0, 0, SEED);
        assertThat(SettlementCorruption.apply(DATE, rows, faults)).isEmpty();
    }

    @Test
    void aDuplicateProbabilityOfOneEmitsEveryRecordTwice() {
        FaultInjection faults = new FaultInjection(0, 0, 0, 0, 0, 0, 1.0, 0, 0, SEED);
        List<SettlementRow> corrupted = SettlementCorruption.apply(DATE, rows, faults);

        assertThat(corrupted).hasSize(rows.size() * 2);
        for (int i = 0; i < corrupted.size(); i += 2) {
            assertThat(corrupted.get(i)).isEqualTo(corrupted.get(i + 1));
        }
    }

    @Test
    void anAmountSkewChangesExactlyOneRecordAndKeepsItsInternalIdentity() {
        FaultInjection faults = new FaultInjection(0, 0, 0, 0, 0, 0, 0, 100, 0, SEED);
        List<SettlementRow> corrupted = SettlementCorruption.apply(DATE, rows, faults);

        assertThat(corrupted).hasSameSizeAs(rows);
        int changed = 0;
        for (int i = 0; i < rows.size(); i++) {
            SettlementRow before = rows.get(i);
            SettlementRow after = corrupted.get(i);
            if (!after.equals(before)) {
                changed++;
                assertThat(after.processorRef()).isEqualTo(before.processorRef());
                assertThat(Math.abs(after.grossMinor() - before.grossMinor())).isEqualTo(100);
            }
            assertThat(after.netMinor()).isEqualTo(after.grossMinor() - after.processorFeeMinor());
        }
        assertThat(changed).isEqualTo(1);
    }

    @Test
    void theSameSeedAndRowsProduceTheSameCorruption() {
        FaultInjection faults = new FaultInjection(0, 0, 0, 0, 0, 0.5, 0.5, 25, 0, SEED);

        assertThat(SettlementCorruption.apply(DATE, rows, faults))
                .isEqualTo(SettlementCorruption.apply(DATE, rows, faults));
    }

    @Test
    void aDifferentSeedProducesDifferentCorruption() {
        FaultInjection first = new FaultInjection(0, 0, 0, 0, 0, 0.5, 0, 0, 0, SEED);
        FaultInjection second = first.withSeed(SEED + 1);

        assertThat(SettlementCorruption.apply(DATE, rows, first))
                .isNotEqualTo(SettlementCorruption.apply(DATE, rows, second));
    }

    private static List<SettlementRow> rows() {
        List<SettlementRow> rows = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            rows.add(SettlementRow.of("CHARGE", "ch_" + i, "key_" + i, "pi_" + i, "mch_1", CAD,
                    1_000 + i, 30, Instant.parse("2026-10-16T00:00:%02dZ".formatted(i))));
        }
        return rows;
    }
}
