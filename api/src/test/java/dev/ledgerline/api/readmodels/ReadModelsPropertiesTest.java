package dev.ledgerline.api.readmodels;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

class ReadModelsPropertiesTest {

    /** The setting is documented as on or off, and YAML and environment values arrive as text. */
    @ParameterizedTest
    @CsvSource({"on, true", "off, false", "true, true", "false, false"})
    void onAndOffAreUnderstood(String value, boolean enabled) {
        var source = new MapConfigurationPropertySource(Map.of("ledgerline.readmodels.enabled", value));

        assertEquals(enabled, new Binder(source).bind("ledgerline.readmodels", ReadModelsProperties.class)
                .get().enabled());
    }

    /** The payments list is replaced by a condition, which must read the setting the same way. */
    @ParameterizedTest
    @CsvSource({"on, true", "off, false", "true, true", "false, false"})
    void theConditionAgrees(String value, boolean enabled) {
        new ApplicationContextRunner().withUserConfiguration(OnlyWhenOn.class)
                .withPropertyValues("ledgerline.readmodels.enabled=" + value)
                .run(context -> assertEquals(enabled, context.containsBean("readModel")));
    }

    @Configuration(proxyBeanMethods = false)
    static class OnlyWhenOn {

        @Bean
        @Conditional(ReadModelsConfiguration.ReadModelsOn.class)
        String readModel() {
            return "on";
        }
    }
}
