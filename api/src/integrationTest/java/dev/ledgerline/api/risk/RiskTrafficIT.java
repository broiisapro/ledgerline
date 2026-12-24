package dev.ledgerline.api.risk;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.RISK_DECISIONS;
import static dev.ledgerline.db.jooq.Tables.RISK_LABELS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.jooq.impl.DSL.count;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.sim.fraud.FraudTraffic;
import dev.ledgerline.sim.fraud.SimulatedPayment;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** One round of labelled traffic against a running server, the way the command sends it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // the traffic moves the simulated clock
        "ledgerline.sim.enabled=true",
        // these replace the properties of PostgresIT, so the background workers are switched off again
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false",
        "ledgerline.payments.recovery.enabled=false",
        "ledgerline.recon.scheduler.enabled=false",
        "ledgerline.payouts.scheduler.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=4"
})
class RiskTrafficIT extends PostgresIT {

    private static final long SEED = 7;

    @LocalServerPort
    private int port;

    @Autowired
    private MerchantProvisioner provisioner;

    @Autowired
    private ApiKeyService apiKeys;

    @Autowired
    private RiskLabelStore labels;

    @Autowired
    private DSLContext dsl;

    @Test
    void aRunLeavesEveryPaymentWithItsLabelAndADecision() {
        List<SimulatedPayment> planned = FraudTraffic.generate(SEED, 1);

        RiskTraffic.Result result = new RiskTraffic("http://localhost:" + port, provisioner, apiKeys, labels)
                .run(SEED, 1);

        Map<String, Integer> expected = planned.stream().map(payment -> payment.label().wireName())
                .collect(Collectors.toMap(Function.identity(), label -> 1, Integer::sum));
        assertThat(storedLabels(result.merchantId())).isEqualTo(expected);
        assertThat(result.labels()).isEqualTo(expected);
        assertThat(dsl.fetchCount(PAYMENT_INTENTS, PAYMENT_INTENTS.MERCHANT_ID.eq(result.merchantId())))
                .isEqualTo(planned.size());

        assertThat(storedDecisions(result.merchantId())).isEqualTo(result.decisions());
        assertThat(result.decisions()).containsOnlyKeys("ALLOW", "REVIEW", "BLOCK");
        assertThat(result.decisions().values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(planned.size());

        assertThat(dsl.fetchCount(RISK_DECISIONS, RISK_DECISIONS.MERCHANT_ID.eq(result.merchantId())
                .and(RISK_DECISIONS.DECIDED_AT.ge(result.from().atOffset(ZoneOffset.UTC)))
                .and(RISK_DECISIONS.DECIDED_AT.lt(result.to().atOffset(ZoneOffset.UTC)))))
                .as("the reported range covers the whole run").isEqualTo(planned.size());
    }

    private Map<String, Integer> storedLabels(String merchantId) {
        return dsl.select(RISK_LABELS.LABEL, count())
                .from(RISK_LABELS)
                .join(PAYMENT_INTENTS).on(PAYMENT_INTENTS.ID.eq(RISK_LABELS.INTENT_ID))
                .where(PAYMENT_INTENTS.MERCHANT_ID.eq(merchantId))
                .groupBy(RISK_LABELS.LABEL)
                .fetchMap(row -> row.value1(), row -> row.value2());
    }

    private Map<String, Integer> storedDecisions(String merchantId) {
        return dsl.select(RISK_DECISIONS.ACTION, count())
                .from(RISK_DECISIONS)
                .where(RISK_DECISIONS.MERCHANT_ID.eq(merchantId))
                .groupBy(RISK_DECISIONS.ACTION)
                .fetchMap(row -> row.value1(), row -> row.value2());
    }
}
