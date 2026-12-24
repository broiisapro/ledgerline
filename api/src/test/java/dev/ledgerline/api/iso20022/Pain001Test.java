package dev.ledgerline.api.iso20022;

import static org.assertj.core.api.Assertions.assertThat;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The pain.001 mapping: the exact document, a lossless round trip, and what the reader refuses. */
class Pain001Test {

    private static final String MERCHANT = "mch_01jfv5m8x2c4e6g8h0k2n4q6s8";

    private static final CreditTransferInitiation INSTRUCTION = new CreditTransferInitiation("po_1",
            Instant.parse("2026-12-24T06:30:15.123456Z"), LocalDate.of(2026, 12, 24),
            new Party("Ledgerline", "LEDGERLINE-PAYOUTS"), "LEDGERLINE-SIMULATED-BANK",
            new Party("Café <Ünion> & \"Sons\" 🍁", "mch_1"), "po_1", Money.of(2_500, CurrencyCode.CAD));

    @Test
    void theDocumentIsExactlyThis() {
        assertThat(text(INSTRUCTION)).isEqualTo("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:pain.001.001.13\"><CstmrCdtTrfInitn>"
                + "<GrpHdr><MsgId>po_1</MsgId><CreDtTm>2026-12-24T06:30:15.123456Z</CreDtTm><NbOfTxs>1</NbOfTxs>"
                + "<CtrlSum>25.00</CtrlSum><InitgPty><Nm>Ledgerline</Nm></InitgPty></GrpHdr>"
                + "<PmtInf><PmtInfId>po_1</PmtInfId><PmtMtd>TRF</PmtMtd>"
                + "<ReqdExctnDt><Dt>2026-12-24</Dt></ReqdExctnDt><Dbtr><Nm>Ledgerline</Nm></Dbtr>"
                + "<DbtrAcct><Id><Othr><Id>LEDGERLINE-PAYOUTS</Id></Othr></Id></DbtrAcct>"
                + "<DbtrAgt><FinInstnId><Othr><Id>LEDGERLINE-SIMULATED-BANK</Id></Othr></FinInstnId></DbtrAgt>"
                + "<CdtTrfTxInf><PmtId><EndToEndId>po_1</EndToEndId></PmtId>"
                + "<Amt><InstdAmt Ccy=\"CAD\">25.00</InstdAmt></Amt>"
                + "<Cdtr><Nm>Café &lt;Ünion&gt; &amp; \"Sons\" 🍁</Nm></Cdtr>"
                + "<CdtrAcct><Id><Othr><Id>mch_1</Id></Othr></Id></CdtrAcct></CdtTrfTxInf></PmtInf>"
                + "</CstmrCdtTrfInitn></Document>");
    }

    @Test
    void theRoundTripLosesNothing() {
        assertThat(Pain001.read(Pain001.write(INSTRUCTION))).isEqualTo(INSTRUCTION);
        SplittableRandom random = new SplittableRandom(20261224L);
        for (int index = 0; index < 1_000; index++) {
            CreditTransferInitiation any = instruction(random, index);
            assertThat(Pain001.read(Pain001.write(any))).isEqualTo(any);
        }
    }

    @Test
    void aPayoutBecomesAnInstructionToPayItsMerchant() {
        Instant createdAt = Instant.parse("2026-12-24T06:30:15Z");
        Payout payout = new Payout("po_7", MerchantId.of(MERCHANT), CurrencyCode.JPY, 2_500, PayoutStatus.IN_TRANSIT,
                LocalDate.of(2026, 12, 24), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                createdAt, Optional.empty());

        CreditTransferInitiation instruction = PayoutMessages.instruction(payout, "  Shop\r\n\u0000Tokyo ");

        assertThat(instruction).isEqualTo(new CreditTransferInitiation("po_7", createdAt,
                LocalDate.of(2026, 12, 24), PayoutMessages.LEDGERLINE, PayoutMessages.LEDGERLINE_BANK,
                new Party("Shop   Tokyo", MERCHANT), "po_7", Money.of(2_500, CurrencyCode.JPY)));
        assertThat(text(instruction)).contains("<InstdAmt Ccy=\"JPY\">2500</InstdAmt>");
        assertThat(PayoutMessages.instruction(payout, "\u0007").creditor().name()).isEqualTo(MERCHANT);
    }

    @Test
    void aLongNameIsCutBetweenCharactersNotInsideOne() {
        String name = Iso20022Text.clean("🍁".repeat(200), 140, "none");

        assertThat(name).isEqualTo("🍁".repeat(140));
        assertThat(Iso20022Text.clean("a\uD83Cb", 140, "none")).as("half a character").isEqualTo("a b");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "<InstdAmt Ccy=\"CAD\">25.00 | <InstdAmt Ccy=\"CAD\">25,00",
            "<InstdAmt Ccy=\"CAD\">25.00 | <InstdAmt Ccy=\"CAD\">26.00",
            "<InstdAmt Ccy=\"CAD\"> | <InstdAmt Ccy=\"GBP\">",
            "<InstdAmt Ccy=\"CAD\"> | <InstdAmt>",
            "<NbOfTxs>1 | <NbOfTxs>2",
            "<PmtMtd>TRF | <PmtMtd>CHK",
            "<Dt>2026-12-24 | <Dt>24/12/2026",
            "<MsgId>po_1</MsgId> | ''",
            "<MsgId>po_1</MsgId> | <MsgId>po_1</MsgId><MsgId>po_2</MsgId>",
            "pain.001.001.13 | pain.001.001.09",
            "</Document> | ''",
    })
    void aDocumentThatIsNotOursIsRefused(String original, String replacement) {
        String document = text(INSTRUCTION);
        assertThat(document).contains(original);

        assertThatThrownBy(() -> read(document.replace(original, replacement)))
                .isInstanceOf(Iso20022Exception.class);
    }

    @Test
    void aDocumentTypeDeclarationIsRefused() {
        String document = text(INSTRUCTION)
                .replace("<Document", "<!DOCTYPE Document [<!ENTITY x SYSTEM \"file:///etc/hosts\">]><Document")
                .replace("<Nm>Ledgerline</Nm>", "<Nm>&x;</Nm>");

        assertThatThrownBy(() -> read(document)).isInstanceOf(Iso20022Exception.class)
                .hasMessageContaining("document type");
    }

    /** Any instruction the writer accepts, with awkward names, any currency and any amount that fits. */
    static CreditTransferInitiation instruction(SplittableRandom random, int index) {
        CurrencyCode currency = CurrencyCode.values()[random.nextInt(CurrencyCode.values().length)];
        return new CreditTransferInitiation("msg_" + index,
                Instant.ofEpochSecond(random.nextLong(0, 4_000_000_000L), random.nextInt(1_000_000) * 1_000L),
                LocalDate.ofEpochDay(random.nextLong(0, 40_000)), party(random), "bank " + index, party(random),
                "e2e_" + index, Money.of(random.nextLong(0, 1_000_000_000_000_000_000L), currency));
    }

    private static Party party(SplittableRandom random) {
        StringBuilder name = new StringBuilder("N");
        String alphabet = "aé&<>\"' ]🍁ß漢";
        int[] points = alphabet.codePoints().toArray();
        for (int index = random.nextInt(100); index > 0; index--) {
            name.appendCodePoint(points[random.nextInt(points.length)]);
        }
        return new Party(name.toString(), "acct-" + random.nextInt(1_000_000));
    }

    private static String text(CreditTransferInitiation instruction) {
        return new String(Pain001.write(instruction), StandardCharsets.UTF_8);
    }

    private static CreditTransferInitiation read(String document) {
        return Pain001.read(document.getBytes(StandardCharsets.UTF_8));
    }
}
