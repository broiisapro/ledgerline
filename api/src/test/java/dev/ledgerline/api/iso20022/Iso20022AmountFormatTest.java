package dev.ledgerline.api.iso20022;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.core.CurrencyCode.JPY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Money;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The classic bug in bank messages: minor units sent as major units ({@code 2500} for 25 dollars),
 * two decimals on a currency that has none, or a decimal comma from the machine's language.
 */
class Iso20022AmountFormatTest {

    private final Locale before = Locale.getDefault();

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(before);
    }

    @ParameterizedTest
    @CsvSource({"2500, CAD, 25.00", "5, CAD, 0.05", "100, EUR, 1.00", "123456789, USD, 1234567.89",
            "2500, JPY, 2500", "1, JPY, 1", "0, CAD, 0.00", "999999999999999999, CAD, 9999999999999999.99"})
    void amountsHaveTheCurrencysDecimalsAndADot(long minor, CurrencyCode currency, String expected) {
        assertThat(Iso20022Amount.format(Money.of(minor, currency))).isEqualTo(expected);
        assertThat(Iso20022Amount.parse(expected, currency)).isEqualTo(Money.of(minor, currency));
    }

    @ParameterizedTest
    @ValueSource(strings = {"de-DE", "fr-CA", "ar-EG-u-nu-arab", "hi-IN-u-nu-deva"})
    void theMachinesLanguageChangesNothing(String language) {
        Locale.setDefault(Locale.forLanguageTag(language));

        assertThat(Iso20022Amount.format(Money.of(123_456_789, CAD))).isEqualTo("1234567.89");
        assertThat(Iso20022Amount.parse("1234567.89", CAD)).isEqualTo(Money.of(123_456_789, CAD));
    }

    @ParameterizedTest
    @EnumSource(CurrencyCode.class)
    void everyCurrencyIsWrittenWithItsOwnNumberOfDecimals(CurrencyCode currency) {
        String text = Iso20022Amount.format(Money.of(12_345, currency));

        int decimals = text.contains(".") ? text.length() - text.indexOf('.') - 1 : 0;
        assertThat(decimals).isEqualTo(currency.minorUnitExponent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"25,00", "1,234.00", "2.5E1", "-25.00", "+25.00", " 25.00", "25.", ".25", "", "25.005",
            "٢٥.٠٠"})
    void anythingElseIsRefusedRatherThanGuessed(String text) {
        assertThatThrownBy(() -> Iso20022Amount.parse(text, CAD)).isInstanceOf(Iso20022Exception.class);
    }

    @Test
    void amountsThatDoNotFitAreRefusedRatherThanRounded() {
        assertThatThrownBy(() -> Iso20022Amount.parse("2500.50", JPY)).isInstanceOf(Iso20022Exception.class);
        assertThatThrownBy(() -> Iso20022Amount.format(Money.of(-1, CAD))).isInstanceOf(Iso20022Exception.class);
        assertThatThrownBy(() -> Iso20022Amount.format(Money.of(Long.MAX_VALUE, CAD)))
                .isInstanceOf(Iso20022Exception.class);
    }
}
