package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.LogCapture;
import dev.ledgerline.api.web.IdempotencyKeyLoggingFilter;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * FR-1.30: no secret ever reaches a log line. The suite runs a representative set of authenticated
 * requests — creating an API key, a failed login, a {@code 501} stub and a request carrying a test
 * PAN — and asserts that nothing matches a card-number or key pattern, in messages or in the
 * logging context. {@link LogCapture} is reusable by any later suite.
 */
@AutoConfigureMockMvc
class NoSecretsInLogsIT extends PostgresIT {

    private static final Pattern CARD_NUMBER = Pattern.compile("\\b4[0-9]{12,18}\\b");
    private static final Pattern API_KEY = Pattern.compile("sk_test_[A-Za-z0-9]{32}");

    @RegisterExtension
    final LogCapture logs = new LogCapture();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void noSecretAppearsInAnyLogLine() throws Exception {
        AuthTestSupport auth = AuthTestSupport.from(context);
        AuthTestSupport.NewMerchant merchant = auth.newMerchant();
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);

        MvcResult created = mockMvc.perform(AuthTestSupport.withSession(post("/v1/api_keys"), session)
                        .header("Idempotency-Key", "ik_logs_create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"logs\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String secret = JsonPath.read(created.getResponse().getContentAsString(), "$.secret");

        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + merchant.email() + "\",\"password\":\"wrong-password\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/v1/reconciliation/runs").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isNotImplemented());

        // a real confirm carrying a test PAN: the card is reduced to brand and last four before
        // anything is persisted or logged, so the full number may not appear in any log line
        MvcResult intent = mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik_logs_intent")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":1000,\"currency\":\"CAD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String intentId = JsonPath.read(intent.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(post("/v1/payment_intents/" + intentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik_logs_pan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"4242424242424242\",\"card_exp_month\":12,"
                                + "\"card_exp_year\":2028,\"card_cvc\":\"123\"}"))
                .andExpect(status().isOk());

        LoggerFactory.getLogger(NoSecretsInLogsIT.class).info("ran the representative request set");

        assertFalse(logs.lines().isEmpty(), "the capture must see lines or this test proves nothing");
        for (String line : logs.lines()) {
            assertFalse(CARD_NUMBER.matcher(line).find(), "a card number reached a log line: " + line);
            assertFalse(API_KEY.matcher(line).find(), "an API key reached a log line: " + line);
            assertFalse(line.contains(secret), "the created key's secret reached a log line: " + line);
        }
    }

    @Test
    void theIdempotencyKeyIsCorrelatedAsAHashPrefixOnly() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(post("/v1/reconciliation/runs")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik_logs_visible")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotImplemented());

        String expected = IdempotencyKeyLoggingFilter.hashPrefix("ik_logs_visible");
        assertTrue(logs.text().contains(expected),
                "the request's log line must carry the hashed idempotency key");
        assertFalse(logs.text().contains("ik_logs_visible"),
                "the raw idempotency key must never be logged");
    }
}
