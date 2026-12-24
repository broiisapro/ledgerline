package dev.ledgerline.api.risk;

import static dev.ledgerline.db.jooq.Tables.RISK_DECISIONS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/** Backtests over one round of labelled traffic that a running server has judged. */
@AutoConfigureMockMvc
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
class RiskBacktestIT extends PostgresIT {

    /** One run serves every test here: a backtest changes nothing. */
    private static RiskTraffic.Result traffic;

    @LocalServerPort
    private int port;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private RiskBacktest backtest;

    @Autowired
    private RiskRulesFile active;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private ObjectMapper json;

    @BeforeEach
    void sendTraffic() {
        if (traffic == null) {
            traffic = new RiskTraffic("http://localhost:" + port, context.getBean(MerchantProvisioner.class),
                    context.getBean(ApiKeyService.class), context.getBean(RiskLabelStore.class)).run(7, 1);
        }
    }

    @Test
    void theActiveRulesDecideEveryPaymentAsTheyDidAtTheTime() throws Exception {
        backtest(active.yaml(), traffic.from(), traffic.to())
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.evaluated").value(payments()))
                .andExpect(jsonPath("$.changed").value(0))
                .andExpect(jsonPath("$.by_action.ALLOW").value(traffic.decisions().get("ALLOW")))
                .andExpect(jsonPath("$.by_action.REVIEW").value(traffic.decisions().get("REVIEW")))
                .andExpect(jsonPath("$.by_action.BLOCK").value(traffic.decisions().get("BLOCK")));
    }

    @Test
    void rulesThatIgnoreCardTestingLetTheBurstThroughAndFindLessFraud() {
        RiskBacktest.Result now = run(active.yaml());
        RiskBacktest.Result without = run(active.yaml().replace("max_attempts: 30", "max_attempts: 1000"));

        assertThat(without.changed()).isEqualTo(burstBlocks()).isPositive();
        assertThat(without.byAction().get(RiskAssessment.Action.ALLOW))
                .isEqualTo(now.byAction().get(RiskAssessment.Action.ALLOW) + burstBlocks());
        assertThat(without.recall()).isLessThan(now.recall());
    }

    @Test
    void aRangeWithoutLabelledPaymentsHasNoPrecisionOrRecall() throws Exception {
        backtest(active.yaml(), traffic.from().minusSeconds(3_600), traffic.from())
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.evaluated").value(0))
                .andExpect(jsonPath("$.precision").value((Object) null))
                .andExpect(jsonPath("$.recall").value((Object) null));
    }

    @Test
    void anotherMerchantsPaymentsAreNotJudged() {
        MerchantId other = AuthTestSupport.from(context).newMerchant().merchantId();

        assertThat(backtest.run(other, active.rules(), traffic.from(), traffic.to()).evaluated()).isZero();
    }

    @Test
    void brokenRulesAnswerWithEveryProblem() throws Exception {
        backtest(active.yaml().replace("review: 50", "review: none").replace("max_attempts: 30", "max_attempts: 0"),
                traffic.from(), traffic.to())
                .andExpect(status().isBadRequest())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(jsonPath("$.detail").value(allOf(containsString("thresholds.review"),
                        containsString("rules.velocity_card_fingerprint.max_attempts"))));
    }

    @Test
    void anEmptyRangeAndAMissingOneAreRefused() throws Exception {
        backtest(active.yaml(), traffic.to(), traffic.to()).andExpect(status().isBadRequest());
        send(Map.of("rules_yaml", active.yaml(), "from", traffic.from().toString()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void theActiveRulesAreServedAsTheyWereLoaded() throws Exception {
        mockMvc.perform(get("/v1/risk/rules").header(HttpHeaders.AUTHORIZATION, "Bearer " + traffic.apiKey()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.version").value(active.rules().version()))
                .andExpect(jsonPath("$.rules_yaml").value(active.yaml()));
    }

    private RiskBacktest.Result run(String yaml) {
        return backtest.run(new MerchantId(traffic.merchantId()), RiskRulesLoader.parse(yaml), traffic.from(),
                traffic.to());
    }

    private int payments() {
        return traffic.decisions().values().stream().mapToInt(Integer::intValue).sum();
    }

    /** Payments only the card's attempts got blocked for. */
    private int burstBlocks() {
        return dsl.fetchCount(RISK_DECISIONS, RISK_DECISIONS.MERCHANT_ID.eq(traffic.merchantId())
                .and(RISK_DECISIONS.ACTION.eq("BLOCK")).and(RISK_DECISIONS.SCORE.eq(100))
                .and(DSL.condition("reasons @> '[{\"rule\": \"velocity_card_fingerprint\", \"fired\": true}]'")));
    }

    private ResultActions backtest(String yaml, Instant from, Instant to) throws Exception {
        return send(Map.of("rules_yaml", yaml, "from", from.toString(), "to", to.toString()));
    }

    private ResultActions send(Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/v1/risk/backtest")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + traffic.apiKey())
                .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }
}
