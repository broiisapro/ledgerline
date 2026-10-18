package dev.ledgerline.core.property;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryValidator;
import dev.ledgerline.core.FxMath;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.fixtures.LedgerFixtures;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.jetbrains.jetCheck.Generator;
import org.jetbrains.jetCheck.PropertyChecker;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * FX arithmetic properties (FR-1.9): the four-posting conversion entry balances per currency, the
 * conversion rounds HALF_EVEN to the target's minor unit (within half a minor unit of the exact
 * product), the exponent of both currencies takes part (JPY has none), and a rate is always a
 * string of exactly eight decimal places.
 */
@Tag("property")
class FxPropertyTest {

    private record FxCase(CurrencyCode from, CurrencyCode to, long fromAmountMinor, long rateUnits) {

        BigDecimal rate() {
            return FxMath.rateRounded(BigDecimal.valueOf(rateUnits, 8).toPlainString());
        }

        long toAmountMinor() {
            return FxMath.convert(fromAmountMinor, from, to, rate());
        }
    }

    @Test
    void conversionEntryBalancesPerCurrency() {
        PropertyChecker.forAll(nonZeroConversions(), FxPropertyTest::assertConversionEntryBalances);
    }

    @Test
    void conversionRoundsHalfEvenWithinHalfAMinorUnit() {
        PropertyChecker.forAll(fxCases(), FxPropertyTest::assertRoundingIsHalfEven);
    }

    @Test
    void rateStringsAlwaysCarryEightDecimalPlaces() {
        assertEquals(8, FxMath.rate("1.5").scale(), "a short rate string is padded to eight decimals");
        assertEquals(8, FxMath.rateRounded("0.1").scale(), "a rounded rate string keeps eight decimals");
        PropertyChecker.forAll(fxCases(), fxCase -> {
            assertEquals(8, fxCase.rate().scale(), () -> "generated rate for " + fxCase);
            BigDecimal implied = FxMath.impliedRate(fxCase.fromAmountMinor(), fxCase.from(),
                    fxCase.toAmountMinor(), fxCase.to());
            assertEquals(8, implied.scale(), () -> "implied rate for " + fxCase);
            return true;
        });
    }

    @Test
    void jpyAndTwoExponentCurrenciesConvertAtTheirExponents() {
        assertEquals(10_000, FxMath.convert(100, CurrencyCode.JPY, CurrencyCode.CAD, BigDecimal.ONE),
                "100 JPY at parity is 100.00 CAD, i.e. 10,000 minor units");
        assertEquals(100, FxMath.convert(10_000, CurrencyCode.CAD, CurrencyCode.JPY, BigDecimal.ONE),
                "100.00 CAD at parity is 100 JPY, i.e. 100 minor units");
        assertEquals(0, FxMath.convert(1, CurrencyCode.JPY, CurrencyCode.CAD, FxMath.rate("0.005")),
                "0.5 CAD cents round HALF_EVEN to even, which is zero");
        assertEquals(2, FxMath.convert(3, CurrencyCode.JPY, CurrencyCode.CAD, FxMath.rate("0.005")),
                "1.5 CAD cents round HALF_EVEN to even, which is two");
    }

    private static boolean assertConversionEntryBalances(FxCase fxCase) {
        long toAmount = fxCase.toAmountMinor();
        List<PostingRequest> postings = List.of(
                new PostingRequest(LedgerFixtures.accountId(1), toAmount, fxCase.to(), Layer.POSTED),
                new PostingRequest(LedgerFixtures.accountId(2), Math.negateExact(toAmount), fxCase.to(), Layer.POSTED),
                new PostingRequest(LedgerFixtures.accountId(3), fxCase.fromAmountMinor(), fxCase.from(), Layer.POSTED),
                new PostingRequest(LedgerFixtures.accountId(4), Math.negateExact(fxCase.fromAmountMinor()),
                        fxCase.from(), Layer.POSTED));

        assertTrue(EntryValidator.validate(postings).isEmpty(),
                () -> "the conversion entry must pass the entry validator for " + fxCase);
        assertEquals(4, postings.size(), "a conversion entry has exactly four postings");
        return true;
    }

    private static boolean assertRoundingIsHalfEven(FxCase fxCase) {
        BigDecimal exact = BigDecimal.valueOf(fxCase.fromAmountMinor())
                .multiply(fxCase.rate())
                .multiply(BigDecimal.ONE.movePointRight(fxCase.to().minorUnitExponent()
                        - fxCase.from().minorUnitExponent()));
        BigDecimal rounded = BigDecimal.valueOf(fxCase.toAmountMinor());
        BigDecimal error = exact.subtract(rounded).abs();

        assertTrue(error.compareTo(new BigDecimal("0.5")) <= 0,
                () -> "conversion " + fxCase + " rounded to " + rounded + " but the exact value is " + exact);
        return true;
    }

    private static Generator<FxCase> fxCases() {
        return Generator.from(data -> {
            CurrencyCode from = data.generate(Generator.sampledFrom(CurrencyCode.values()));
            CurrencyCode to = data.generate(Generator.sampledFrom(currenciesExcept(from)));
            long amount = data.generate(Generator.integers(1, 1_000_000_000).map(Integer::longValue));
            long rateUnits = data.generate(Generator.integers(1, 100_000_000).map(Integer::longValue));
            return new FxCase(from, to, amount, rateUnits);
        });
    }

    /** Conversions that a zero-amount posting would make invalid are excluded from the entry property. */
    private static Generator<FxCase> nonZeroConversions() {
        return fxCases().suchThat(fxCase -> fxCase.toAmountMinor() != 0);
    }

    private static List<CurrencyCode> currenciesExcept(CurrencyCode excluded) {
        List<CurrencyCode> others = new ArrayList<>();
        for (CurrencyCode candidate : CurrencyCode.values()) {
            if (candidate != excluded) {
                others.add(candidate);
            }
        }
        return others;
    }
}
