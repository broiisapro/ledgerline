package dev.ledgerline.api.readmodels;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class ReadModelsPropertiesTest {

    /** The setting is documented as on or off, and YAML and environment values arrive as text. */
    @ParameterizedTest
    @CsvSource({"on, true", "off, false", "true, true", "false, false"})
    void onAndOffAreUnderstood(String value, boolean enabled) {
        var source = new MapConfigurationPropertySource(Map.of("ledgerline.readmodels.enabled", value));

        assertEquals(enabled, new Binder(source).bind("ledgerline.readmodels", ReadModelsProperties.class)
                .get().enabled());
    }
}
