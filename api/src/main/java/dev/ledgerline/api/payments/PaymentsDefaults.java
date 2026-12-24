package dev.ledgerline.api.payments;

import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Payment beans that step aside when the application declares its own.
 *
 * <p>{@code @ConditionalOnMissingBean} only sees beans that were registered before it runs, and
 * ordinary configurations are read in an order nobody should depend on. An auto-configuration is
 * left out of the component scan and read after all of them, so a replacement is always seen.
 */
@AutoConfiguration
class PaymentsDefaults {

    @Bean
    @ConditionalOnMissingBean
    PaymentsListQuery defaultPaymentsListQuery(DSLContext dsl, PaymentIntents intents, PaymentIntentRows rows) {
        return new DefaultPaymentsListQuery(dsl, intents, rows);
    }
}
