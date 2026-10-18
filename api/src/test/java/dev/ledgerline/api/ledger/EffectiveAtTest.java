package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * FR-1.7's effective time: the new entry takes the clock's instant, unless some touched account
 * already has a later effective time, in which case the entry inherits that instant so the
 * account's history stays monotone.
 */
class EffectiveAtTest {

    private static final Instant T0 = Instant.parse("2026-10-17T14:03:21.123456Z");

    @Test
    void usesTheClockWhenEveryAccountIsOlder() {
        assertEquals(T0, JooqLedgerService.nextEffectiveAt(T0, List.of(T0.minusSeconds(60), Instant.EPOCH)));
    }

    @Test
    void usesTheLatestTouchedAccountWhenTheClockWentBackwards() {
        Instant last = T0.plusSeconds(3600);

        assertEquals(last, JooqLedgerService.nextEffectiveAt(T0, List.of(T0, last)));
    }

    @Test
    void anAccountAtExactlyTheClockInstantDoesNotMoveTheEntry() {
        assertEquals(T0, JooqLedgerService.nextEffectiveAt(T0, List.of(T0)));
    }

    @Test
    void anEntryTouchingNoAccountsKeepsTheClockInstant() {
        assertEquals(T0, JooqLedgerService.nextEffectiveAt(T0, List.of()));
    }
}
