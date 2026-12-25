package dev.ledgerline.api.iso20022;

import dev.ledgerline.api.iso20022.CreditTransferInitiation.Party;
import java.time.Instant;
import java.time.OffsetDateTime;
import javax.xml.stream.XMLStreamException;

/** The parts that {@link Pain001} and {@link Pacs008} write and read the same way. */
final class MessageParts {

    static final String ONE_PAYMENT = "1";

    private MessageParts() {
    }

    static void party(XmlWriter xml, String role, Party party) throws XMLStreamException {
        xml.element(role, () -> xml.leaf("Nm", party.name()));
        xml.element(role + "Acct", () -> xml.element("Id", () ->
                xml.element("Othr", () -> xml.leaf("Id", party.account()))));
    }

    static Party party(XmlElement parent, String role) {
        return new Party(parent.text(role, "Nm"), parent.text(role + "Acct", "Id", "Othr", "Id"));
    }

    static void agent(XmlWriter xml, String role, String bank) throws XMLStreamException {
        xml.element(role, () -> xml.element("FinInstnId", () ->
                xml.element("Othr", () -> xml.leaf("Id", bank))));
    }

    static String agent(XmlElement parent, String role) {
        return parent.text(role, "FinInstnId", "Othr", "Id");
    }

    static Instant instant(String text) {
        return OffsetDateTime.parse(text).toInstant();
    }

    static void require(boolean holds, String rule) {
        if (!holds) {
            throw new Iso20022Exception(rule);
        }
    }
}
