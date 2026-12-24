package dev.ledgerline.api.ledger;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Applies {@code ledgerline.ledger.concurrency}; an unknown name stops the application from starting. */
@Configuration
public class ConcurrencyStrategyConfiguration {

    @Bean
    public ConcurrencyStrategy concurrencyStrategy(
            @Value("${ledgerline.ledger.concurrency:optimistic}") String name) {
        return ConcurrencyStrategy.parse(name);
    }

    /**
     * Replaces Spring Boot's template, so that every transaction opened through
     * {@code TransactionHelper} suits the strategy. A ledger write often joins a transaction that a
     * request or a worker opened, and the isolation level has to be set when it begins.
     */
    @Bean
    public TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager,
                                                   ConcurrencyStrategy strategy) {
        return strategy.transactionTemplate(transactionManager);
    }
}
