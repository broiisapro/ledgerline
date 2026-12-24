package dev.ledgerline.sim;

import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;

/**
 * FR-1.13's settlement corruption: per business date, deterministically drop a record, duplicate a
 * record, skew the gross amount of exactly one record (and recompute its net, so the file stays
 * internally consistent but disagrees with the ledger — an {@code AMOUNT_MISMATCH} break for
 * reconciliation), and add phantom records whose processor reference exists nowhere in the ledger
 * (the {@code MISSING_IN_LEDGER} break of decision K39). The decisions are derived from the master
 * seed, the business date and the record's own reference, so the same seed and inputs always
 * corrupt the same file the same way.
 */
public final class SettlementCorruption {

    private static final String PHANTOM_MERCHANT = "mch_phantom";
    private static final int PHANTOM_MAX_AMOUNT_MINOR = 50_000;
    private static final Phantom CARD_PHANTOM = new Phantom("CHARGE", "ch", "pi", 30);

    private SettlementCorruption() {
    }

    /**
     * What an invented record looks like in a given file: its record type, the id prefixes of its
     * processor reference and ledger object, and the fee every real record of that type carries.
     */
    public record Phantom(String recordType, String refPrefix, String objectPrefix, long feeMinor) {
    }

    static List<SettlementRow> apply(LocalDate businessDateUtc, List<SettlementRow> rows, FaultInjection faults) {
        return apply(businessDateUtc, rows, faults, CARD_PHANTOM);
    }

    public static List<SettlementRow> apply(LocalDate businessDateUtc, List<SettlementRow> rows,
            FaultInjection faults, Phantom phantom) {
        List<SettlementRow> corrupted = corruptExisting(businessDateUtc, rows, faults);
        addPhantoms(businessDateUtc, corrupted, faults, phantom);
        corrupted.sort(Comparator.comparing(SettlementRow::occurredAt).thenComparing(SettlementRow::processorRef));
        return corrupted;
    }

    private static List<SettlementRow> corruptExisting(LocalDate businessDateUtc, List<SettlementRow> rows,
            FaultInjection faults) {
        int skewIndex = -1;
        if (faults.settlementAmountSkewMinor() > 0 && !rows.isEmpty()) {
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

    /**
     * Adds {@code settlementPhantomCount} rows that no charge, refund, dispute or payout backs. They
     * are a separate pass so drop, duplicate and skew can never change their fate: a phantom always
     * appears exactly once, which is what makes {@code smoke.sh --inject-breaks} produce exactly one
     * {@code MISSING_IN_LEDGER} break. The reference, key and amount are seed-derived, so the record
     * is identical across runs and across restarts.
     */
    private static void addPhantoms(LocalDate businessDateUtc, List<SettlementRow> corrupted,
            FaultInjection faults, Phantom phantom) {
        for (int index = 0; index < faults.settlementPhantomCount(); index++) {
            String derivation = businessDateUtc + ":phantom:" + index;
            SplittableRandom draw = DeterministicRandom.stream(faults.seed(), derivation, "settlement-phantom");
            long grossMinor = 1 + draw.nextInt(PHANTOM_MAX_AMOUNT_MINOR);
            Instant occurredAt = businessDateUtc.atTime(12, 0).toInstant(ZoneOffset.UTC).plusSeconds(index);
            corrupted.add(SettlementRow.of(phantom.recordType(),
                    SimIds.derive(phantom.refPrefix(), faults.seed(), derivation),
                    SimIds.derive("ik", faults.seed(), derivation),
                    SimIds.derive(phantom.objectPrefix(), faults.seed(), derivation),
                    PHANTOM_MERCHANT,
                    CurrencyCode.CAD,
                    grossMinor,
                    phantom.feeMinor(),
                    occurredAt));
        }
    }
}
