package dev.ledgerline.api.iso20022;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.iso20022.CreditTransferInitiation.Party;
import dev.ledgerline.api.payouts.Payout;
import dev.ledgerline.api.payouts.PayoutStatus;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Money;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.SplittableRandom;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.xml.sax.SAXException;

/** What {@link Pain001} writes is valid against the official {@code pain.001.001.13} schema. */
class Pain001SchemaTest {

    private static OfficialSchema schema;

    @BeforeAll
    static void loadTheSchema() throws SAXException {
        schema = OfficialSchema.of("pain.001.001.13");
    }

    @ParameterizedTest
    @EnumSource(CurrencyCode.class)
    void aPayoutIsValidInEveryCurrency(CurrencyCode currency) {
        assertValid(PayoutMessages.instruction(payout(currency, 2_500), "Café <Ünion> & \"Sons\" 🍁"));
    }

    @Test
    void theLongestTextsAndTheLargestAmountAreValid() {
        String id = "x".repeat(CreditTransferInitiation.MAX_ID);
        Party party = new Party("é".repeat(CreditTransferInitiation.MAX_NAME),
                "a".repeat(CreditTransferInitiation.MAX_ACCOUNT));

        assertValid(new CreditTransferInitiation(id, Instant.parse("2026-12-24T06:30:15.123456789Z"),
                LocalDate.of(2026, 12, 24), party, id, party, id,
                Money.of(999_999_999_999_999_999L, CurrencyCode.CAD)));
        assertValid(new CreditTransferInitiation("m", Instant.EPOCH, LocalDate.EPOCH, new Party("n", "a"), "b",
                new Party("n", "a"), "e", Money.of(0, CurrencyCode.JPY)));
    }

    @Test
    void generatedInstructionsAreValid() {
        SplittableRandom random = new SplittableRandom(20261224L);
        for (int index = 0; index < 1_000; index++) {
            assertValid(Pain001Test.instruction(random, index));
        }
    }

    /** Shows that the schema is really applied: each of these is one step away from a valid message. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "<InstdAmt Ccy=\"CAD\">25.00 | <InstdAmt Ccy=\"CAD\">25,00",
            "<InstdAmt Ccy=\"CAD\"> | <InstdAmt>",
            "<InstdAmt Ccy=\"CAD\"> | <InstdAmt Ccy=\"cad\">",
            "<PmtMtd>TRF | <PmtMtd>WIRE",
            "<Dt>2026-12-24 | <Dt>24/12/2026",
            "<NbOfTxs>1</NbOfTxs> | ''",
            "<PmtInfId>po_7</PmtInfId><PmtMtd>TRF</PmtMtd> | <PmtMtd>TRF</PmtMtd><PmtInfId>po_7</PmtInfId>",
            "pain.001.001.13 | pain.001.001.09",
    })
    void aBrokenMessageIsNotValid(String original, String replacement) {
        String document = new String(Pain001.write(PayoutMessages.instruction(payout(CurrencyCode.CAD, 2_500),
                "Shop")), StandardCharsets.UTF_8);
        assertThat(document).contains(original);

        assertThatThrownBy(() -> schema.validate(
                document.replace(original, replacement).getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(SAXException.class);
    }

    private static void assertValid(CreditTransferInitiation instruction) {
        assertThatCode(() -> schema.validate(Pain001.write(instruction)))
                .as("%s", instruction).doesNotThrowAnyException();
    }

    private static Payout payout(CurrencyCode currency, long amountMinor) {
        return new Payout("po_7", MerchantId.of("mch_01jfv5m8x2c4e6g8h0k2n4q6s8"), currency, amountMinor,
                PayoutStatus.IN_TRANSIT, LocalDate.of(2026, 12, 24), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Instant.parse("2026-12-24T06:30:15.123456Z"), Optional.empty());
    }
}
