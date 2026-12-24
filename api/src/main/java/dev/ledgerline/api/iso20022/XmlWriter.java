package dev.ledgerline.api.iso20022;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;

/** A thin layer over StAX that writes one namespaced document, element by element. */
final class XmlWriter {

    /** What goes inside an element. */
    interface Body {
        void write() throws XMLStreamException;
    }

    private final StringWriter text = new StringWriter();
    private final XMLStreamWriter xml;

    private XmlWriter() throws XMLStreamException {
        this.xml = XMLOutputFactory.newDefaultFactory().createXMLStreamWriter(text);
    }

    interface Document {
        void write(XmlWriter writer) throws XMLStreamException;
    }

    /** The UTF-8 bytes of a {@code Document} element in {@code namespace}. */
    static byte[] document(String namespace, Document content) {
        try {
            XmlWriter writer = new XmlWriter();
            writer.xml.writeStartDocument("UTF-8", "1.0");
            writer.xml.writeStartElement("Document");
            writer.xml.writeDefaultNamespace(namespace);
            content.write(writer);
            writer.xml.writeEndElement();
            writer.xml.writeEndDocument();
            writer.xml.close();
            return writer.text.toString().getBytes(StandardCharsets.UTF_8);
        } catch (XMLStreamException failure) {
            throw new Iso20022Exception("the message could not be written", failure);
        }
    }

    void element(String name, Body body) throws XMLStreamException {
        xml.writeStartElement(name);
        body.write();
        xml.writeEndElement();
    }

    void leaf(String name, String value) throws XMLStreamException {
        element(name, () -> xml.writeCharacters(value));
    }

    void amount(String name, String value, String currency) throws XMLStreamException {
        xml.writeStartElement(name);
        xml.writeAttribute("Ccy", currency);
        xml.writeCharacters(value);
        xml.writeEndElement();
    }
}
