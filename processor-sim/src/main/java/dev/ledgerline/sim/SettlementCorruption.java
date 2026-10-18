package dev.ledgerline.sim;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * FR-1.13's settlement corruption: per business date, deterministically drop a record, duplicate a
 * record, or skew the gross amount of exactly one record (and recompute its net, so the file stays
 * internally consistent but disagrees with the ledger — an {@code AMOUNT_MISMATCH} break for
 * reconciliation). The decisions are derived from the master seed, the business date and the
 * record's own reference, so the same seed and inputs always corrupt the same file the same way.
 */
final class SettlementCorruption {

    private SettlementCorruption() {
    }

    static List<SettlementRow> apply(LocalDate businessDateUtc, List<SettlementRow> rows, FaultInjection faults) {
        if (rows.isEmpty()) {
            return rows;
        }
        int skewIndex = -1;
        if (faults.settlementAmountSkewMinor() > 0) {
            SplittableRandom skew = DeterministicRandom.stream(faults.seed(),
                    businessDateUtc.toString(), "settlement-skew-index");
            skewIndex = skew.nextInt(rows.size());
        }
        List<SettlementRow> corrupted = new ArrayList<>(rows.size());
        for (int index = 0; index < rows.size(); index++) {
            SettlementRow row = rows.get(index);
            SplittableRandom draw = DeterministicRandom.stream(faults.seed(),
                    row.recordType() + "#" + row.processorRef(), "settlement-corruption");
            if (draw.nextDouble() < faults.settlementDropProbability()) {
                continue;
            }
            boolean duplicate = draw.nextDouble() < faults.settlementDuplicateProbability();
            if (index == skewIndex) {
                long direction = draw.nextBoolean() ? 1 : -1;
                row = row.withGross(Math.addExact(row.grossMinor(),
                        Math.multiplyExact(direction, faults.settlementAmountSkewMinor())));
            }
            corrupted.add(row);
            if (duplicate) {
                corrupted.add(row);
            }
        }
        return corrupted;
    }
}
