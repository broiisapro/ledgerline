package dev.ledgerline.api.iso20022;

import static dev.ledgerline.api.iso20022.MessageParts.ONE_PAYMENT;
import static dev.ledgerline.api.iso20022.MessageParts.agent;
import static dev.ledgerline.api.iso20022.MessageParts.instant;
import static dev.ledgerline.api.iso20022.MessageParts.party;
import static dev.ledgerline.api.iso20022.MessageParts.require;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Money;
import java.time.DateTimeException;
import java.time.LocalDate;

/**
 * Writes and reads {@code pain.001.001.13}, the message a company sends its bank to make a payment.
 * Each message carries exactly one payment. Accounts and the bank are given by their simulator ids
 * under {@code Othr}, because the simulated bank has no IBANs or BICs.
 */
public final class Pain001 {

    public static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:pain.001.001.13";

    private static final String TRANSFER = "TRF";

    private Pain001() {
    }

    /** The same instruction always gives the same bytes. */
    public static byte[] write(CreditTransferInitiation instruction) {
        String amount = Iso20022Amount.format(instruction.amount());
        return XmlWriter.document(NAMESPACE, xml -> xml.element("CstmrCdtTrfInitn", () -> {
            xml.element("GrpHdr", () -> {
                xml.leaf("MsgId", instruction.messageId());
                xml.leaf("CreDtTm", instruction.createdAt().toString());
                xml.leaf("NbOfTxs", ONE_PAYMENT);
                xml.leaf("CtrlSum", amount);
                xml.element("InitgPty", () -> xml.leaf("Nm", instruction.debtor().name()));
            });
            xml.element("PmtInf", () -> {
                xml.leaf("PmtInfId", instruction.messageId());
                xml.leaf("PmtMtd", TRANSFER);
                xml.element("ReqdExctnDt", () -> xml.leaf("Dt", instruction.executionDate().toString()));
                party(xml, "Dbtr", instruction.debtor());
                agent(xml, "DbtrAgt", instruction.debtorAgent());
                xml.element("CdtTrfTxInf", () -> {
                    xml.element("PmtId", () -> xml.leaf("EndToEndId", instruction.endToEndId()));
                    xml.element("Amt", () ->
                            xml.amount("InstdAmt", amount, instruction.amount().currency().name()));
                    party(xml, "Cdtr", instruction.creditor());
                });
            });
        }));
    }

    /** Reads a message {@link #write} could have produced; anything else is an {@link Iso20022Exception}. */
    public static CreditTransferInitiation read(byte[] xml) {
        XmlElement message = XmlElement.parse(xml, NAMESPACE).at("CstmrCdtTrfInitn");
        XmlElement header = message.at("GrpHdr");
        XmlElement block = message.at("PmtInf");
        XmlElement transfer = block.at("CdtTrfTxInf");
        XmlElement instructed = transfer.at("Amt", "InstdAmt");
        try {
            CurrencyCode currency = CurrencyCode.valueOf(instructed.attribute("Ccy"));
            Money amount = Iso20022Amount.parse(instructed.text(), currency);
            require(ONE_PAYMENT.equals(header.text("NbOfTxs")), "NbOfTxs must be 1");
            require(amount.equals(Iso20022Amount.parse(header.text("CtrlSum"), currency)),
                    "CtrlSum must equal the payment's amount");
            require(TRANSFER.equals(block.text("PmtMtd")), "PmtMtd must be TRF");
            return new CreditTransferInitiation(header.text("MsgId"),
                    instant(header.text("CreDtTm")),
                    LocalDate.parse(block.text("ReqdExctnDt", "Dt")),
                    party(block, "Dbtr"),
                    agent(block, "DbtrAgt"),
                    party(transfer, "Cdtr"),
                    transfer.text("PmtId", "EndToEndId"),
                    amount);
        } catch (DateTimeException | IllegalArgumentException invalid) {
            throw new Iso20022Exception("the message has a value that can't be read: " + invalid.getMessage(),
                    invalid);
        }
    }
}
