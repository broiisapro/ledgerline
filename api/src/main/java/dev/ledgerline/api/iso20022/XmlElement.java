package dev.ledgerline.api.iso20022;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** An element read with StAX: its attributes, its text and its children in order. */
final class XmlElement {

    private final String name;
    private final Map<String, String> attributes = new LinkedHashMap<>();
    private final List<XmlElement> children = new ArrayList<>();
    private final StringBuilder text = new StringBuilder();

    private XmlElement(String name) {
        this.name = name;
    }

    /**
     * Reads a document whose root is {@code Document} in {@code namespace}. A document type
     * declaration is refused, so a message can never make the parser read files or addresses.
     */
    static XmlElement parse(byte[] xml, String namespace) {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
            List<XmlElement> open = new ArrayList<>();
            XmlElement root = null;
            while (reader.hasNext()) {
                switch (reader.next()) {
                    case XMLStreamConstants.DTD ->
                            throw new Iso20022Exception("a bank message can't have a document type declaration");
                    case XMLStreamConstants.START_ELEMENT -> {
                        if (!namespace.equals(reader.getNamespaceURI())) {
                            throw new Iso20022Exception("expected the namespace " + namespace + ", found "
                                    + reader.getNamespaceURI());
                        }
                        XmlElement element = new XmlElement(reader.getLocalName());
                        for (int index = 0; index < reader.getAttributeCount(); index++) {
                            element.attributes.put(reader.getAttributeLocalName(index),
                                    reader.getAttributeValue(index));
                        }
                        if (open.isEmpty()) {
                            root = element;
                        } else {
                            open.getLast().children.add(element);
                        }
                        open.add(element);
                    }
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                        if (!open.isEmpty()) {
                            open.getLast().text.append(reader.getText());
                        }
                    }
                    case XMLStreamConstants.END_ELEMENT -> open.removeLast();
                    default -> {
                    }
                }
            }
            if (root == null || !root.name.equals("Document")) {
                throw new Iso20022Exception("the root element must be Document");
            }
            return root;
        } catch (XMLStreamException malformed) {
            throw new Iso20022Exception("the message is not well-formed XML", malformed);
        }
    }

    /** The one element at this path; missing or repeated anywhere along it is an error. */
    XmlElement at(String... path) {
        XmlElement current = this;
        for (String step : path) {
            List<XmlElement> found = current.children.stream().filter(child -> child.name.equals(step)).toList();
            if (found.size() != 1) {
                throw new Iso20022Exception("expected one " + step + " in " + current.name + ", found "
                        + found.size());
            }
            current = found.getFirst();
        }
        return current;
    }

    /** Like {@link #at}, for an element that may be missing. */
    Optional<XmlElement> optional(String step) {
        return children.stream().anyMatch(child -> child.name.equals(step)) ? Optional.of(at(step))
                : Optional.empty();
    }

    String text(String... path) {
        return at(path).text.toString();
    }

    String attribute(String attribute) {
        String value = attributes.get(attribute);
        if (value == null) {
            throw new Iso20022Exception(name + " has no " + attribute + " attribute");
        }
        return value;
    }
}
