package dev.ledgerline.api;

import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.support.AuthTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * FR-1.22: every error is RFC 9457 problem+json with {@code type, title, status, code, detail} and
 * the {@code request_id} of the request, and every path that no workstream has implemented yet
 * answers {@code 501} in that shape instead of a Tomcat error page. {@code /v1} paths require an
 * API key since issue #19, so the stub tests authenticate with {@link AuthTestSupport}.
 */
@AutoConfigureMockMvc
class ProblemJsonIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    private String authorization;

    @BeforeEach
    void authenticate() {
        authorization = AuthTestSupport.from(context).newMerchant().authorization();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/ledger/accounts", "/v1/ledger/entries", "/v1/payment_intents", "/v1/webhook_endpoints",
            "/v1/reconciliation/runs"})
    void unimplementedPathsAnswer501ProblemJson(String path) throws Exception {
        mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isNotImplemented())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("https://ledgerline.test/problems/not_implemented"))
                .andExpect(jsonPath("$.title").value("Not implemented"))
                .andExpect(jsonPath("$.status").value(501))
                .andExpect(jsonPath("$.code").value("not_implemented"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(path)))
                .andExpect(jsonPath("$.request_id", startsWith("req_")));
    }

    @Test
    void mutatingPathsAnswer501TooAndEveryRequestGetsItsOwnId() throws Exception {
        // since the idempotency filter (FR-1.18) a mutating POST carries its Idempotency-Key; these
        // two requests keep distinct keys so both reach the stub instead of replaying each other
        String first = mockMvc.perform(post("/v1/ledger/transfers")
                        .header(HttpHeaders.AUTHORIZATION, authorization)
                        .header("Idempotency-Key", "problem-json-first")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotImplemented())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andReturn().getResponse().getContentAsString();

        String second = mockMvc.perform(post("/v1/ledger/transfers")
                        .header(HttpHeaders.AUTHORIZATION, authorization)
                        .header("Idempotency-Key", "problem-json-second")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotImplemented())
                .andReturn().getResponse().getContentAsString();

        org.junit.jupiter.api.Assertions.assertNotEquals(first, second,
                "each request carries its own request_id, so two answers can never be identical");
    }

    @Test
    void unknownPathsUnderV1FallThroughToTheSameShape() throws Exception {
        mockMvc.perform(get("/v1/no/such/path").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.code").value("not_implemented"))
                .andExpect(jsonPath("$.request_id", startsWith("req_")));
    }

    @Test
    void v1WithoutAKeyIs401ProblemJson() throws Exception {
        mockMvc.perform(get("/v1/ledger/accounts"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("https://ledgerline.test/problems/unauthenticated"))
                .andExpect(jsonPath("$.title").value("Unauthenticated"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.code").value("unauthenticated"))
                .andExpect(jsonPath("$.request_id", startsWith("req_")));
    }

    @Test
    void publicPathsDoNotRequireAKey() throws Exception {
        // login is implemented since issue #20; an empty body is a 400, not a 401, which proves
        // the path is public
        mockMvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());
    }

    @Test
    void healthIsUpAndUnproblematic() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }
}
