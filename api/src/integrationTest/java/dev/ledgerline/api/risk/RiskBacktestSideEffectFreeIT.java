package dev.ledgerline.api.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.sim.fraud.FraudLabel;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/** A backtest leaves no trace: the rows of every table are counted before and after. */
@AutoConfigureMockMvc
class RiskBacktestSideEffectFreeIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private RiskBacktest backtest;

    @Autowired
    private RiskRulesFile active;

    @Autowired
    private RiskLabelStore labels;

    @Autowired
    private Clock clock;

    @Autowired
    private ObjectMapper json;

    private AuthTestSupport.NewMerchant merchant;
    private Instant from;

    /** One payment of each action, so every branch of the rules has something to work on. */
    @BeforeEach
    void judgeSomePayments() throws Exception {
        from = clock.instant().minusSeconds(1);
        merchant = AuthTestSupport.from(context).newMerchant();
        pay(4_200, "CA", FraudLabel.NORMAL);
        pay(4_200, "US", FraudLabel.COUNTRY_MISMATCH);
        pay(200_000, "US", FraudLabel.OUTSIZED_AMOUNT);
    }

    @Test
    void aBacktestThatDecidesEverythingDifferentlyChangesNoTable() {
        Map<String, Integer> before = rowsOfEveryTable();

        RiskBacktest.Result result = backtest.run(merchant.merchantId(), blockEverythingAbroad(), from, now());

        assertThat(result.evaluated()).isEqualTo(3);
        assertThat(result.changed()).as("the held payment would be blocked").isEqualTo(1);
        assertThat(rowsOfEveryTable()).isEqualTo(before);
    }

    /** Through the API the request itself is remembered, like every POST, and nothing else. */
    @Test
    void theEndpointOnlyRemembersItsOwnRequest() throws Exception {
        Map<String, Integer> expected = rowsOfEveryTable();
        expected.merge("idempotency_keys", 1, Integer::sum);

        send("/v1/risk/backtest", Map.of("rules_yaml", active.yaml(), "from", from.toString(), "to", now().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evaluated").value(3));

        assertThat(rowsOfEveryTable()).isEqualTo(expected);
    }

    private RiskRules blockEverythingAbroad() {
        return RiskRulesLoader.parse(active.yaml().replace("country_mismatch:\n    weight: 50",
                "country_mismatch:\n    weight: 100"));
    }

    private Instant now() {
        return clock.instant().plusSeconds(1);
    }

    private Map<String, Integer> rowsOfEveryTable() {
        List<String> tables = dsl.select(DSL.field("tablename", String.class))
                .from("pg_tables").where("schemaname = 'public'")
                // the migration tool's own table, which the application has no access to
                .and("tablename <> 'flyway_schema_history'")
                .fetchInto(String.class);
        assertThat(tables).contains("payment_intents", "journal_entries", "outbox_events", "risk_decisions");
        Map<String, Integer> rows = new TreeMap<>();
        for (String table : tables) {
            rows.put(table, dsl.fetchCount(DSL.table(DSL.name(table))));
        }
        return rows;
    }

    private void pay(long amountMinor, String cardCountry, FraudLabel label) throws Exception {
        String body = send("/v1/payment_intents", Map.of("amount_minor", amountMinor, "currency", "CAD",
                "metadata", Map.of("simulated_card_country", cardCountry)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");
        labels.save(id, label, clock.instant());
        send("/v1/payment_intents/" + id + "/confirm", Map.of("payment_method", "pm_test_visa"))
                .andExpect(status().isOk());
    }

    private ResultActions send(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path)
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }
}
