package dev.ledgerline.api.rails;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.api.processor.EmbeddedProcessorEngine;
import dev.ledgerline.api.processor.ProcessorClientConfig;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.SimClock;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

/** The rail follows the processor's mode unless it is given its own. */
class RailClientConfigTest {

    private static final Instant T0 = Instant.parse("2026-10-17T12:00:00Z");

    private final ApplicationContextRunner contexts = new ApplicationContextRunner()
            .withInitializer(context -> {
                try {
                    new YamlPropertySourceLoader()
                            .load("simulator", new ClassPathResource("sim-contract-test.yaml"))
                            .forEach(context.getEnvironment().getPropertySources()::addLast);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            })
            .withBean(Clock.class, () -> SimClock.at(T0))
            .withUserConfiguration(ProcessorClientConfig.class, RailClientConfig.class);

    @Test
    void itIsEmbeddedByDefaultAndSharesTheProcessorsFaults() {
        contexts.run(context -> {
            RailClient client = context.getBean(RailClient.class);
            assertThat(client).isInstanceOf(EmbeddedRailClient.class);
            assertThat(context.getBean(EmbeddedRailEngine.class).engine()).isPresent();

            context.getBean(EmbeddedProcessorEngine.class).engine()
                    .updateFaults(new FaultInjection(0, 0, 1, 0, 0, 0, 0, 0, 0, 1));

            assertThat(client.create(new RailClient.RailRequest("mr_1", "mch_1", "payer@example.test", 100,
                    CurrencyCode.CAD, null, T0.plusSeconds(60)), "key"))
                    .isEqualTo(new RailClient.CreateOutcome.Unknown("server_error"));
        });
    }

    @Test
    void onlyDemoModeCanAnswerForThePayer() {
        for (String mode : new String[] {"embedded", "http"}) {
            ApplicationContextRunner inMode = contexts.withPropertyValues("ledgerline.processor.mode=" + mode);
            inMode.withPropertyValues("ledgerline.sim.enabled=false")
                    .run(context -> assertThat(context).doesNotHaveBean(SimulatedPayer.class));
            inMode.withPropertyValues("ledgerline.sim.enabled=true").run(context -> assertThat(context)
                    .hasSingleBean(SimulatedPayer.class).hasSingleBean(RailClient.class));
        }
    }

    @Test
    void itFollowsTheProcessorToHttp() {
        contexts.withPropertyValues("ledgerline.processor.mode=http").run(context -> {
            assertThat(context.getBean(RailClient.class)).isInstanceOf(HttpRailClient.class);
            assertThat(context.getBean(EmbeddedRailEngine.class).engine()).isEmpty();
        });
    }

    @Test
    void itsOwnModeWinsAndAnEmptyOneCountsAsUnset() {
        contexts.withPropertyValues("ledgerline.rail.mode=http").run(context ->
                assertThat(context.getBean(RailClient.class)).isInstanceOf(HttpRailClient.class));
        contexts.withPropertyValues("ledgerline.processor.mode=http", "ledgerline.rail.mode=embedded")
                .run(context ->
                        assertThat(context.getBean(RailClient.class)).isInstanceOf(EmbeddedRailClient.class));
        contexts.withPropertyValues("ledgerline.processor.mode=http", "ledgerline.rail.mode=").run(context ->
                assertThat(context.getBean(RailClient.class)).isInstanceOf(HttpRailClient.class));
    }
}
