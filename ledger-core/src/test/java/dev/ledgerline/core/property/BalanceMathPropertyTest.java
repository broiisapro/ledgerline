package dev.ledgerline.core.property;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.BalanceMath;
import dev.ledgerline.core.NormalSide;
import org.jetbrains.jetCheck.Generator;
import org.jetbrains.jetCheck.PropertyChecker;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The balance-presentation properties of FR-1.4: presentation is an involution per side (applying
 * it twice returns the storage value), available never exceeds posted when an encumbrance exists,
 * and pending is posted plus the pending delta — in every account type's normal direction.
 */
@Tag("property")
class BalanceMathPropertyTest {

    private record BalanceCase(long postedMinor, long pendingDeltaMinor, long encumberedMinor) {
    }

    @Test
    void presentationIsAnInvolutionForEverySide() {
        PropertyChecker.forAll(storageAmounts(), value -> {
            for (NormalSide side : NormalSide.values()) {
                assertEquals(value, side.present(side.present(value)), () -> side + " twice on " + value);
            }
            return true;
        });
    }

    @Test
    void availableNeverExceedsPostedWhenAnEncumbranceExists() {
        PropertyChecker.forAll(balanceCases(), balanceCase -> {
            for (AccountType type : AccountType.values()) {
                NormalSide side = type.normalSide();
                long posted = side.present(balanceCase.postedMinor());
                long available = BalanceMath.presentedAvailable(side, balanceCase.postedMinor(),
                        balanceCase.encumberedMinor());
                assertTrue(available <= posted,
                        () -> type + " presentation: available " + available + " must not exceed posted " + posted
                                + " while encumbered=" + balanceCase.encumberedMinor());
            }
            return true;
        });
    }

    @Test
    void pendingIsPostedPlusThePendingDelta() {
        PropertyChecker.forAll(balanceCases(), balanceCase -> {
            for (NormalSide side : NormalSide.values()) {
                long expected = Math.addExact(side.present(balanceCase.postedMinor()),
                        side.present(balanceCase.pendingDeltaMinor()));
                assertEquals(expected,
                        BalanceMath.presentedPending(side, balanceCase.postedMinor(), balanceCase.pendingDeltaMinor()),
                        () -> side + " pending for " + balanceCase);
            }
            return true;
        });
    }

    private static Generator<Long> storageAmounts() {
        return Generator.integers(-1_000_000_000, 1_000_000_000).map(Integer::longValue);
    }

    /** Small enough that every exact sum stays far from {@code long} overflow. */
    private static Generator<BalanceCase> balanceCases() {
        return Generator.from(data -> new BalanceCase(
                data.generate(storageAmounts()),
                data.generate(storageAmounts()),
                nonzero(data.generate(storageAmounts()))));
    }

    private static long nonzero(long value) {
        return value == 0 ? 1 : value;
    }
}
