package dev.ledgerline.api.iso20022;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Pattern;

/**
 * Amounts as bank messages spell them: major units with exactly the currency's decimals and a dot,
 * so 2500 minor units are {@code 25.00} in CAD and {@code 2500} in JPY. Neither direction uses the
 * machine's language, and neither rounds: an amount that doesn't fit the currency is an error.
 */
final class Iso20022Amount {

    private static final int MAX_DIGITS = 18;
    private static final Pattern DECIMAL = Pattern.compile("[0-9]{1,18}(\\.[0-9]{1,5})?");

    private Iso20022Amount() {
    }

    static String format(Money money) {
        if (money.isNegative()) {
            throw new Iso20022Exception("a bank message amount can't be negative: " + money);
        }
        BigDecimal major = money.toMajorUnits();
        if (major.precision() > MAX_DIGITS) {
            throw new Iso20022Exception("a bank message amount has at most " + MAX_DIGITS + " digits: " + money);
        }
        return major.toPlainString();
    }

    static Money parse(String text, CurrencyCode currency) {
        if (!DECIMAL.matcher(text).matches()) {
            throw new Iso20022Exception("not a decimal amount: " + text);
        }
        try {
            BigDecimal minor = new BigDecimal(text).movePointRight(currency.minorUnitExponent())
                    .setScale(0, RoundingMode.UNNECESSARY);
            return Money.of(minor.longValueExact(), currency);
        } catch (ArithmeticException tooPrecise) {
            throw new Iso20022Exception(text + " doesn't fit " + currency, tooPrecise);
        }
    }
}
