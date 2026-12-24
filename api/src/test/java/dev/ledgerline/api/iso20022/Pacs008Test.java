package dev.ledgerline.api.iso20022;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.iso20022.InterbankTransfer.Payer;
import dev.ledgerline.api.rails.MoneyRequest;
import dev.ledgerline.api.rails.MoneyRequestStatus;
import dev.ledgerline.core.CurrencyCode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.xml.sax.SAXException;

/** The pacs.008 mapping: the exact document, a lossless round trip, and the official schema. */
class Pacs008Test {

    private static final String MERCHANT = "mch_01jfv5m8x2c4e6g8h0k2n4q6s8";
    /** Late on the 24th in UTC, already the 25th further east. */
    private static final Instant ACCEPTED_AT = Instant.parse("2026-12-24T23:59:59.123456Z");

    private static OfficialSchema schema;

    @BeforeAll
    static void loadTheSchema() throws SAXException {
        schema = OfficialSchema.of("pacs.008.001.14");
    }

    @Test
    void anAcceptedRequestBecomesExactlyThisDocument() {
        InterbankTransfer transfer = MoneyRequestMessages.transfer(
                request("payer@example.test", 2_500, Optional.of("Invoice 7 & <8>")), "Café \"Ünion\"");

        assertThat(text(transfer)).isEqualTo("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:pacs.008.001.14\"><FIToFICstmrCdtTrf>"
                + "<GrpHdr><MsgId>mr_7</MsgId><CreDtTm>2026-12-24T23:59:59.123456Z</CreDtTm><NbOfTxs>1</NbOfTxs>"
                + "<SttlmInf><SttlmMtd>CLRG</SttlmMtd></SttlmInf></GrpHdr>"
                + "<CdtTrfTxInf><PmtId><EndToEndId>mr_7</EndToEndId><TxId>rail_7</TxId></PmtId>"
                + "<IntrBkSttlmAmt Ccy=\"CAD\">25.00</IntrBkSttlmAmt><IntrBkSttlmDt>2026-12-24</IntrBkSttlmDt>"
                + "<ChrgBr>SLEV</ChrgBr><Dbtr><Nm>payer@example.test</Nm></Dbtr>"
                + "<DbtrAcct><Prxy><Id>payer@example.test</Id></Prxy></DbtrAcct>"
                + "<DbtrAgt><FinInstnId><Othr><Id>SIMULATED-PAYER-BANK</Id></Othr></FinInstnId></DbtrAgt>"
                + "<CdtrAgt><FinInstnId><Othr><Id>LEDGERLINE-SIMULATED-BANK</Id></Othr></FinInstnId></CdtrAgt>"
                + "<Cdtr><Nm>Café \"Ünion\"</Nm></Cdtr>"
                + "<CdtrAcct><Id><Othr><Id>" + MERCHANT + "</Id></Othr></Id></CdtrAcct>"
                + "<RmtInf><Ustrd>Invoice 7 &amp; &lt;8&gt;</Ustrd></RmtInf></CdtTrfTxInf>"
                + "</FIToFICstmrCdtTrf></Document>");
        assertValid(transfer);
        assertThat(Pacs008.read(Pacs008.write(transfer))).isEqualTo(transfer);
    }

    @Test
    void theLongestHandleAndMemoFitAndOnlyTheNameIsCut() {
        String handle = "é".repeat(254);

        InterbankTransfer transfer = MoneyRequestMessages.transfer(
                request(handle, 999_999_999_999_999_999L, Optional.of("m".repeat(140))), "Shop");

        assertThat(transfer.debtor()).isEqualTo(new Payer("é".repeat(140), handle));
        assertThat(transfer.remittance()).contains("m".repeat(140));
        assertValid(transfer);
    }

    @Test
    void aMemoWithNothingPrintableIsLeftOut() {
        for (Optional<String> memo : List.of(Optional.<String>empty(), Optional.of(" \u0007 "))) {
            InterbankTransfer transfer = MoneyRequestMessages.transfer(request("payer", 1, memo), "Shop");

            assertThat(transfer.remittance()).isEmpty();
            assertThat(text(transfer)).doesNotContain("RmtInf");
            assertValid(transfer);
        }
    }

    @Test
    void generatedTransfersAreValidAndTheRoundTripLosesNothing() {
        SplittableRandom random = new SplittableRandom(20261224L);
        for (int index = 0; index < 1_000; index++) {
            // the pain.001 generator already makes awkward names, dates and amounts
            CreditTransferInitiation any = Pain001Test.instruction(random, index);
            InterbankTransfer transfer = new InterbankTransfer(any.messageId(), any.createdAt(),
                    any.executionDate(), any.endToEndId(), "tx_" + index, any.amount(),
                    new Payer(any.debtor().name(), any.debtor().name() + any.creditor().name()), any.debtorAgent(),
                    any.creditor(), "other " + any.debtorAgent(),
                    index % 3 == 0 ? Optional.empty() : Optional.of(any.debtor().name()));

            assertThat(Pacs008.read(Pacs008.write(transfer))).isEqualTo(transfer);
            assertValid(transfer);
        }
    }

    @ParameterizedTest
    @EnumSource(value = MoneyRequestStatus.class, names = "ACCEPTED", mode = EnumSource.Mode.EXCLUDE)
    void onlyAnAcceptedRequestHasATransfer(MoneyRequestStatus status) {
        MoneyRequest accepted = request("payer", 1, Optional.empty());
        MoneyRequest other = new MoneyRequest(accepted.id(), accepted.merchantId(), "payer", 1, CurrencyCode.CAD,
                Optional.empty(), status, Optional.empty(), accepted.railRef(), Optional.empty(), Optional.empty(),
                ACCEPTED_AT, accepted.resolvedAt(), ACCEPTED_AT, ACCEPTED_AT);

        assertThatThrownBy(() -> MoneyRequestMessages.transfer(other, "Shop"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Each of these is one step away from a valid message, so the schema and the reader both refuse it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "<IntrBkSttlmAmt Ccy=\"CAD\">25.00 | <IntrBkSttlmAmt Ccy=\"CAD\">25,00",
            "<IntrBkSttlmAmt Ccy=\"CAD\"> | <IntrBkSttlmAmt>",
            "<SttlmMtd>CLRG | <SttlmMtd>CASH",
            "<ChrgBr>SLEV</ChrgBr> | ''",
            "<IntrBkSttlmDt>2026-12-24 | <IntrBkSttlmDt>24/12/2026",
            "<NbOfTxs>1</NbOfTxs> | ''",
            "pacs.008.001.14 | pacs.008.001.08",
    })
    void aBrokenMessageIsRefused(String original, String replacement) {
        String document = text(MoneyRequestMessages.transfer(request("payer", 2_500, Optional.empty()), "Shop"));
        assertThat(document).contains(original);
        byte[] broken = document.replace(original, replacement).getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> schema.validate(broken)).isInstanceOf(SAXException.class);
        assertThatThrownBy(() -> Pacs008.read(broken)).isInstanceOf(Iso20022Exception.class);
    }

    private static MoneyRequest request(String payerHandle, long amountMinor, Optional<String> memo) {
        Instant createdAt = ACCEPTED_AT.minusSeconds(60);
        return new MoneyRequest("mr_7", MerchantId.of(MERCHANT), payerHandle, amountMinor, CurrencyCode.CAD, memo,
                MoneyRequestStatus.ACCEPTED, Optional.empty(), Optional.of("rail_7"), Optional.of("je_7"),
                Optional.empty(), ACCEPTED_AT.plusSeconds(60), Optional.of(ACCEPTED_AT), createdAt, ACCEPTED_AT);
    }

    private static void assertValid(InterbankTransfer transfer) {
        assertThatCode(() -> schema.validate(Pacs008.write(transfer))).as("%s", transfer)
                .doesNotThrowAnyException();
    }

    private static String text(InterbankTransfer transfer) {
        return new String(Pacs008.write(transfer), StandardCharsets.UTF_8);
    }
}
