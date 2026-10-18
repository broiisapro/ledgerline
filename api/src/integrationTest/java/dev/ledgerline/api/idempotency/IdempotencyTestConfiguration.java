package dev.ledgerline.api.idempotency;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.MerchantLedgers;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** Registers the test-only idempotency endpoints for the ITs in this package. */
@TestConfiguration(proxyBeanMethods = false)
public class IdempotencyTestConfiguration {

    @Bean
    TestEffectProbe testEffectProbe() {
        return new TestEffectProbe();
    }

    @Bean
    TestIdempotencyEndpoint testIdempotencyEndpoint(MerchantLedgers ledgers, CurrentMerchant currentMerchant,
            TransactionHelper transactions, IdempotencyContext idempotency, TestEffectProbe probe) {
        return new TestIdempotencyEndpoint(ledgers, currentMerchant, transactions, idempotency, probe);
    }
}
