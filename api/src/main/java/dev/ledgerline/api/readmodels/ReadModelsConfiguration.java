package dev.ledgerline.api.readmodels;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.streaming.EventConsumers;
import dev.ledgerline.api.streaming.StreamingProperties;
import java.time.Clock;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Runs the consumers of the read models when {@code ledgerline.readmodels.enabled} is on. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ReadModelsProperties.class)
public class ReadModelsConfiguration {

    @Bean
    EventConsumers readModelConsumers(ReadModelsProperties properties, ObjectProvider<ReadModel> readModels,
            StreamingProperties streaming, DSLContext dsl, TransactionHelper transactions, Clock clock) {
        return new EventConsumers(properties.enabled(), readModels.orderedStream().toList(), streaming, dsl,
                transactions, clock);
    }
}
