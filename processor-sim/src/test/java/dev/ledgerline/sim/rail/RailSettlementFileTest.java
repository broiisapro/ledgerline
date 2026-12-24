package dev.ledgerline.sim.rail;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.SimClock;
import dev.ledgerline.sim.rail.RailEngine.CreateRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** The rail settlement file: exact bytes, UTC business dates and the shared corruption settings. */
class RailSettlementFileTest {

    private static final long SEED = 20261017L;
    private static final Instant T0 = Instant.parse("2026-10-17T23:59:58Z");
    private static final LocalDate DAY_ONE = LocalDate.of(2026, 10, 17);
    private static final LocalDate DAY_TWO = LocalDate.of(2026, 10, 18);
    private static final String HEADER = "settlement_date,record_type,processor_ref,idempotency_key,"
            + "ledgerline_object_id,merchant_ref,currency,gross_minor,processor_fee_minor,net_minor,occurred_at";

    private final SimClock clock = SimClock.at(T0);

    @Test
    void theFileHasTheSharedLayoutWithItsOwnRecordType() {
        RailEngine rail = engine(FaultInjection.clean(SEED));
        String ref = accept(rail, "key,1", 2_500);

        assertThat(rail.settlementCsv(DAY_ONE)).isEqualTo(HEADER + "\r\n"
                + "2026-10-17,MONEY_REQUEST," + ref
                + ",\"key,1\",mr_1,mch_1,CAD,2500,0,2500,2026-10-17T23:59:58Z\r\n");
    }

    @Test
    void amountsDoNotDependOnTheMachinesLanguage() {
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"));
            RailEngine rail = engine(FaultInjection.clean(SEED));
            accept(rail, "key-1", 1_234_567);

            assertThat(rail.settlementCsv(DAY_ONE)).contains(",CAD,1234567,0,1234567,2026-10-17T");
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    void onlyAcceptedRequestsSettleAndOnTheUtcDateTheyWereAccepted() {
        RailEngine rail = engine(FaultInjection.clean(SEED));
        create(rail, "open", 100);
        rail.decline(create(rail, "declined", 200));
        rail.cancel(create(rail, "cancelled", 300));
        String beforeMidnight = accept(rail, "first", 400);
        String acrossMidnight = create(rail, "second", 500);
        clock.advance(Duration.ofSeconds(2));
        rail.accept(acrossMidnight);

        assertThat(rows(rail, DAY_ONE)).singleElement().asString().contains(beforeMidnight, ",400,0,400,");
        assertThat(rows(rail, DAY_TWO)).singleElement().asString()
                .startsWith("2026-10-18,").contains(acrossMidnight).endsWith("2026-10-18T00:00:00Z");
        assertThat(rail.settlementCsv(LocalDate.of(2026, 10, 19))).isEqualTo(HEADER + "\r\n");
    }

    @Test
    void theSameSeedAndInputsGiveTheSameBytes() {
        FaultInjection corrupting = new FaultInjection(0, 0, 0, 0, 0, 0.3, 0.3, 7, 2, 0, SEED);
        RailEngine first = engine(corrupting);
        RailEngine second = engine(corrupting);
        for (int index = 0; index < 40; index++) {
            accept(first, "key-" + index, 1_000 + index);
            accept(second, "key-" + (39 - index), 1_000 + 39 - index);
        }

        assertThat(second.settlementCsv(DAY_ONE)).isEqualTo(first.settlementCsv(DAY_ONE));
    }

    @Test
    void theSettlementFaultsCorruptTheRailFileToo() {
        assertThat(corrupted(new FaultInjection(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, SEED))).isEmpty();
        assertThat(corrupted(new FaultInjection(0, 0, 0, 0, 0, 0, 1, 0, 0, 0, SEED))).hasSize(2)
                .allMatch(row -> row.contains(",2500,0,2500,"));
        assertThat(corrupted(new FaultInjection(0, 0, 0, 0, 0, 0, 0, 7, 0, 0, SEED))).singleElement()
                .asString().containsAnyOf(",2507,0,2507,", ",2493,0,2493,");
        assertThat(corrupted(new FaultInjection(0, 0, 0, 0, 0, 0, 0, 0, 1, 0, SEED))).hasSize(2)
                .filteredOn(row -> row.contains(",mch_phantom,")).singleElement().asString()
                .startsWith("2026-10-17,MONEY_REQUEST,rail_").contains(",mr_");
    }

    private List<String> corrupted(FaultInjection faults) {
        RailEngine rail = engine(faults);
        accept(rail, "key-1", 2_500);
        return rows(rail, DAY_ONE);
    }

    private RailEngine engine(FaultInjection faults) {
        return SimulatedRailEngineTest.engine(faults, clock);
    }

    private static List<String> rows(RailEngine rail, LocalDate date) {
        return rail.settlementCsv(date).lines().skip(1).toList();
    }

    private static String accept(RailEngine rail, String key, long amountMinor) {
        String ref = create(rail, key, amountMinor);
        rail.accept(ref);
        return ref;
    }

    private static String create(RailEngine rail, String key, long amountMinor) {
        return rail.create(new CreateRequest(key, "payer@example.test", amountMinor, CurrencyCode.CAD, null,
                T0.plus(Duration.ofDays(7)), "mr_1", "mch_1")).request().railRef();
    }
}
