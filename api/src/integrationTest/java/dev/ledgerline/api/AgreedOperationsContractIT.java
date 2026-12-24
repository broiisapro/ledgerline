package dev.ledgerline.api;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Operations that are in the contract before, or while, they are being built. Each gets a request
 * the contract allows, and its answer must be one the contract documents. The status itself is left
 * open on purpose: it is {@code 501} (or {@code 404} for a simulator control) until the operation
 * exists and something else afterwards, and both are right here. What an operation does is proven
 * by its own tests.
 */
@AutoConfigureMockMvc
class AgreedOperationsContractIT extends PostgresIT {

    @DynamicPropertySource
    static void demoMode(DynamicPropertyRegistry registry) {
        registry.add("ledgerline.sim.enabled", () -> true);
        // keep this extra application context cheap on the shared database
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 2);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private IdGenerator ids;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void newMerchant() {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant();
    }

    @ParameterizedTest
    @CsvSource({
            "/v1/money_requests,",
            "/v1/money_requests/{id}, mr",
            "/v1/money_requests/{id}/pacs008, mr",
            "/v1/payouts/{id}/pain001, po",
            "/v1/risk/rules,",
            "/v1/reports/daily_summary?from=2026-10-01&to=2026-10-31&currency=CAD,",
            "/v1/read_models/status,"})
    void readsAnswerAsDocumented(String path, String idPrefix) throws Exception {
        mockMvc.perform(get(withId(path, idPrefix)).header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(ContractValidation.valid());
    }

    @ParameterizedTest
    @CsvSource({
            "/v1/money_requests/{id}/cancel, mr",
            "/v1/webhook_endpoints/{id}/rotate_secret, whe"})
    void writesWithoutABodyAnswerAsDocumented(String path, String idPrefix) throws Exception {
        mockMvc.perform(post(withId(path, idPrefix))
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", ids.next("ik")))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void reviewingAPaymentAnswersAsDocumented() throws Exception {
        write("/v1/payment_intents/" + ids.next("pi") + "/review", "{\"decision\":\"approve\"}");
    }

    @Test
    void askingForMoneyAnswersAsDocumented() throws Exception {
        write("/v1/money_requests", """
                {"payer_handle": "payer@example.test", "amount_minor": 2500, "currency": "CAD",
                 "memo": "Invoice 1042", "expires_at": "2099-01-01T00:00:00Z"}
                """);
    }

    @Test
    void aRiskBacktestAnswersAsDocumented() throws Exception {
        write("/v1/risk/backtest", """
                {"rules_yaml": "version: candidate", "from": "2026-10-01T00:00:00Z", "to": "2026-11-01T00:00:00Z"}
                """);
    }

    @ParameterizedTest
    @ValueSource(strings = {"accept", "decline"})
    void theSimulatedPayerAnswersAsDocumented(String action) throws Exception {
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);

        mockMvc.perform(withSession(
                        post("/sim-control/rail/requests/" + ids.next("mr") + "/" + action), session))
                .andExpect(ContractValidation.valid());
    }

    private void write(String path, String body) throws Exception {
        mockMvc.perform(post(path)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", ids.next("ik"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(ContractValidation.valid());
    }

    private String withId(String path, String idPrefix) {
        return idPrefix == null ? path : path.replace("{id}", ids.next(idPrefix));
    }
}
