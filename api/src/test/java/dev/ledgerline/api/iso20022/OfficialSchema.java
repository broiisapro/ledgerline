package dev.ledgerline.api.iso20022;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.XMLConstants;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import org.xml.sax.SAXException;

/**
 * The official schema of a bank message, as {@code scripts/fetch-iso20022-xsd.sh} leaves it in
 * {@code build/iso20022/}. Without the file a test is skipped, except where
 * {@code LEDGERLINE_ISO20022_REQUIRED=true} says it has to be there: then the test fails.
 */
final class OfficialSchema {

    private static final Path DIRECTORY = Path.of("..", "build", "iso20022");

    private final Schema schema;

    private OfficialSchema(Schema schema) {
        this.schema = schema;
    }

    static OfficialSchema of(String message) throws SAXException {
        Path file = DIRECTORY.resolve(message + ".xsd");
        boolean present = Files.isRegularFile(file);
        if (Boolean.parseBoolean(System.getenv("LEDGERLINE_ISO20022_REQUIRED"))) {
            assertThat(present).as("%s, from scripts/fetch-iso20022-xsd.sh", file).isTrue();
        }
        assumeTrue(present, () -> file + " is missing; run scripts/fetch-iso20022-xsd.sh");

        SchemaFactory factory = SchemaFactory.newDefaultInstance();
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return new OfficialSchema(factory.newSchema(file.toFile()));
    }

    /** Throws the first thing the schema doesn't allow. */
    void validate(byte[] document) throws SAXException, IOException {
        Validator validator = schema.newValidator();
        validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        validator.validate(new StreamSource(new ByteArrayInputStream(document)));
    }
}
