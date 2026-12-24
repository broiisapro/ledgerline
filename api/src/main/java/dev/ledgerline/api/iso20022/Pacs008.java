package dev.ledgerline.api.iso20022;

import static dev.ledgerline.api.iso20022.MessageParts.ONE_PAYMENT;
import static dev.ledgerline.api.iso20022.MessageParts.agent;
import static dev.ledgerline.api.iso20022.MessageParts.instant;
import static dev.ledgerline.api.iso20022.MessageParts.party;
import static dev.ledgerline.api.iso20022.MessageParts.require;

import dev.ledgerline.api.iso20022.InterbankTransfer.Payer;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Money;
import java.time.DateTimeException;
import java.time.LocalDate;

/**
 * Writes and reads {@code pacs.008.001.14}, the message one bank sends another to move a customer's
 * money. Each message carries exactly one payment. The payer is given by their alias under
 * {@code Prxy}, since the rail knows no account number for them; the payee's account and both banks
 * by their simulator ids under {@code Othr}.
 */
public final class Pacs008 {

    public static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:pacs.008.001.14";

    /** The banks settle through the rail's clearing system. */
    private static final String THROUGH_CLEARING = "CLRG";
    /** Charges follow the rail's own rules; it takes none. */
    private static final String BY_SERVICE_LEVEL = "SLEV";

    private Pacs008() {
    }

    /** The same transfer always gives the same bytes. */
    public static byte[] write(InterbankTransfer transfer) {
        String amount = Iso20022Amount.format(transfer.amount());
        return XmlWriter.document(NAMESPACE, xml -> xml.element("FIToFICstmrCdtTrf", () -> {
            xml.element("GrpHdr", () -> {
                xml.leaf("MsgId", transfer.messageId());
                xml.leaf("CreDtTm", transfer.createdAt().toString());
                xml.leaf("NbOfTxs", ONE_PAYMENT);
                xml.element("SttlmInf", () -> xml.leaf("SttlmMtd", THROUGH_CLEARING));
            });
            xml.element("CdtTrfTxInf", () -> {
                xml.element("PmtId", () -> {
                    xml.leaf("EndToEndId", transfer.endToEndId());
                    xml.leaf("TxId", transfer.transactionId());
                });
                xml.amount("IntrBkSttlmAmt", amount, transfer.amount().currency().name());
                xml.leaf("IntrBkSttlmDt", transfer.settlementDate().toString());
                xml.leaf("ChrgBr", BY_SERVICE_LEVEL);
                xml.element("Dbtr", () -> xml.leaf("Nm", transfer.debtor().name()));
                xml.element("DbtrAcct", () -> xml.element("Prxy", () -> xml.leaf("Id", transfer.debtor().alias())));
                agent(xml, "DbtrAgt", transfer.debtorAgent());
                agent(xml, "CdtrAgt", transfer.creditorAgent());
                party(xml, "Cdtr", transfer.creditor());
                if (transfer.remittance().isPresent()) {
                    xml.element("RmtInf", () -> xml.leaf("Ustrd", transfer.remittance().get()));
                }
            });
        }));
    }

    /** Reads a message {@link #write} could have produced; anything else is an {@link Iso20022Exception}. */
    public static InterbankTransfer read(byte[] xml) {
        XmlElement message = XmlElement.parse(xml, NAMESPACE).at("FIToFICstmrCdtTrf");
        XmlElement header = message.at("GrpHdr");
        XmlElement transfer = message.at("CdtTrfTxInf");
        XmlElement settled = transfer.at("IntrBkSttlmAmt");
        try {
            require(ONE_PAYMENT.equals(header.text("NbOfTxs")), "NbOfTxs must be 1");
            require(THROUGH_CLEARING.equals(header.text("SttlmInf", "SttlmMtd")), "SttlmMtd must be CLRG");
            require(BY_SERVICE_LEVEL.equals(transfer.text("ChrgBr")), "ChrgBr must be SLEV");
            return new InterbankTransfer(header.text("MsgId"),
                    instant(header.text("CreDtTm")),
                    LocalDate.parse(transfer.text("IntrBkSttlmDt")),
                    transfer.text("PmtId", "EndToEndId"),
                    transfer.text("PmtId", "TxId"),
                    Iso20022Amount.parse(settled.text(), CurrencyCode.valueOf(settled.attribute("Ccy"))),
                    new Payer(transfer.text("Dbtr", "Nm"), transfer.text("DbtrAcct", "Prxy", "Id")),
                    agent(transfer, "DbtrAgt"),
                    party(transfer, "Cdtr"),
                    agent(transfer, "CdtrAgt"),
                    transfer.optional("RmtInf").map(remittance -> remittance.text("Ustrd")));
        } catch (DateTimeException | IllegalArgumentException invalid) {
            throw new Iso20022Exception("the message has a value that can't be read: " + invalid.getMessage(),
                    invalid);
        }
    }
}
