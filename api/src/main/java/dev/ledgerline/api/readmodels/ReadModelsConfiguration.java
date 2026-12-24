package dev.ledgerline.api.readmodels;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.streaming.EventConsumers;
import dev.ledgerline.api.streaming.StreamingProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** {@code ledgerline.readmodels.enabled} runs the consumers and answers queries from their tables. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ReadModelsProperties.class)
public class ReadModelsConfiguration {

    @Bean
    EventConsumers readModelConsumers(ReadModelsProperties properties, ObjectProvider<ReadModel> readModels,
            StreamingProperties streaming, DSLContext dsl, TransactionHelper transactions, Clock clock) {
        return new EventConsumers(properties.enabled(), readModels.orderedStream().toList(), streaming, dsl,
                transactions, clock);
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
}
