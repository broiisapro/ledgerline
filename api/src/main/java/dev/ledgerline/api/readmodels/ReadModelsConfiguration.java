package dev.ledgerline.api.readmodels;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.payments.PaymentsListQuery;
import dev.ledgerline.api.streaming.EventConsumers;
import dev.ledgerline.api.streaming.StreamingProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import java.time.Duration;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** {@code ledgerline.readmodels.enabled} runs the consumers and answers queries from their tables. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ReadModelsProperties.class)
public class ReadModelsConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(ReadModelsConfiguration.class);
    private static final Duration BACKFILL_PAUSE = Duration.ofSeconds(10);

    @Bean
    EventConsumers readModelConsumers(ReadModelsProperties properties, ObjectProvider<ReadModel> readModels,
            StreamingProperties streaming, DSLContext dsl, TransactionHelper transactions, Clock clock) {
        return new EventConsumers(properties.enabled(), readModels.orderedStream().toList(), streaming, dsl,
                transactions, clock);
    }

    /** Replaces the query on the source table, which steps aside for it. */
    @Bean
    @Conditional(ReadModelsOn.class)
    PaymentsListQuery readModelPaymentsListQuery(DSLContext dsl) {
        return new ReadModelPaymentsListQuery(dsl);
    }

    /** Runs beside the application, which doesn't have to wait for it. */
    @Bean
    ApplicationRunner paymentsBackfillAtStart(ReadModelsProperties properties, PaymentsBackfill backfill) {
        return arguments -> {
            if (properties.enabled()) {
                Thread.ofVirtual().name("payments-backfill").start(() -> publishMissing(backfill));
            }
        };
    }

    private static void publishMissing(PaymentsBackfill backfill) {
        try {
            while (true) {
                try {
                    LOG.info("published a first event for {} payments", backfill.publishMissing());
                    return;
                } catch (RuntimeException failure) {
                    LOG.warn("could not publish the missing payment events and will try again", failure);
                    Thread.sleep(BACKFILL_PAUSE);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Bean
    ReadModelRebuild readModelRebuild(DSLContext dsl, TransactionHelper transactions, EventConsumers consumers) {
        return new ReadModelRebuild(dsl, transactions, consumers::catchUp);
    }

    @Bean
    DailySummaryQuery dailySummaryQuery(ReadModelsProperties properties, DSLContext dsl) {
        return properties.enabled() ? new ReadModelDailySummaryQuery(dsl) : new SourceDailySummaryQuery(dsl);
    }

    @Bean
    ReadModelStatus readModelStatus(ReadModelsProperties properties, ObjectProvider<ReadModel> readModels,
            StreamingProperties streaming, DSLContext dsl, Clock clock) {
        return new ReadModelStatus(properties.enabled(), readModels.orderedStream().toList(), dsl, clock,
                streaming.settleTime());
    }

    /** {@code ledgerline_read_model_lag_seconds{consumer}}. */
    @Bean
    MeterBinder readModelLag(ReadModelStatus status) {
        return registry -> status.consumers().forEach(consumer -> Gauge
                .builder("ledgerline.read.model.lag", status, current -> current.lag(consumer).toMillis() / 1000.0)
                .description("Age of the oldest event the consumer has not handled")
                .baseUnit("seconds")
                .tag("consumer", consumer)
                .strongReference(true)
                .register(registry));
    }

    /** The setting itself, because "on" is not the "true" that Spring's own condition looks for. */
    static class ReadModelsOn implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return Binder.get(context.getEnvironment()).bind("ledgerline.readmodels.enabled", Boolean.class)
                    .orElse(false);
        }
    }
}
