package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * FR-1.22 dashboard sessions: login, logout, {@code /auth/me}, session-authenticated {@code /v1}
 * requests, and CSRF on mutating session requests (decisions K14, K9).
 */
@AutoConfigureMockMvc
class SessionAuthenticationIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant();
    }

    @Test
    void wrongPasswordAndUnknownEmailAreTheSame401InvalidCredentials() throws Exception {
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + merchant.email() + "\",\"password\":\"not-the-password\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("invalid_credentials"));

        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody@ledgerline.test\",\"password\":\"whatever\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("invalid_credentials"));
    }

    @Test
    void loginSetsBothCookiesAndMeReturnsTheContractSession() throws Exception {
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);

        assertNotNull(session.session(), "login must create the ll_session session");
        assertNotNull(session.csrfToken(), "login must deliver the ll_csrf token");

        mockMvc.perform(withSession(get("/auth/me"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.email").value(merchant.email()))
                .andExpect(jsonPath("$.user.role").value("owner"))
                .andExpect(jsonPath("$.merchant.id").value(merchant.merchantId().value()))
                .andExpect(jsonPath("$.merchant.default_api_version").value("2027-02-01"))
                // K26: the declared Session fields the dashboard reads
                .andExpect(jsonPath("$.csrf_token").value(session.csrfToken()))
                .andExpect(jsonPath("$.demo_mode").value(false))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void loginReturnsTheSameDeclaredSessionFields() throws Exception {
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + merchant.email() + "\",\"password\":\""
                                + merchant.password() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.csrf_token").isNotEmpty())
                .andExpect(jsonPath("$.demo_mode").value(false))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void meWithoutASessionIs401() throws Exception {
        mockMvc.perform(get("/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    @Test
    void aSessionAuthenticatesV1Requests() throws Exception {
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);

        mockMvc.perform(get("/v1/money_requests"))
                .andExpect(status().isUnauthorized());

        // the money-request endpoints are a later phase; reaching the 501 proves the session
        // authenticated the request
        mockMvc.perform(withSession(get("/v1/money_requests"), session))
                .andExpect(status().isNotImplemented());
    }

    @Test
    void aSessionMutationWithoutTheCsrfTokenIs403() throws Exception {
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);

        // session and cookie, but no X-CSRF-Token header
        mockMvc.perform(post("/v1/api_keys")
                        .session(session.session())
                        .cookie(session.sessionCookie())
                        .cookie(session.csrfCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"no csrf\"}"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("csrf_token_invalid"));

        // session and cookie, but a header that does not match the token
        mockMvc.perform(post("/v1/api_keys")
                        .session(session.session())
                        .cookie(session.sessionCookie())
                        .cookie(session.csrfCookie())
                        .header("X-CSRF-Token", "not-the-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bad csrf\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("csrf_token_invalid"));
    }

    @Test
    void bearerRequestsAreNotSubjectToCsrf() throws Exception {
        mockMvc.perform(post("/v1/money_requests")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik_test_no_csrf")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotImplemented());
    }

    @Test
    void anUnknownVersionHeaderOnASessionIs400() throws Exception {
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);

        mockMvc.perform(withSession(get("/v1/money_requests"), session)
                        .header("Ledgerline-Version", "1999-01-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("unknown_api_version"));
    }

    @Test
    void logoutEndsTheSession() throws Exception {
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);

        mockMvc.perform(withSession(post("/auth/logout"), session))
                .andExpect(status().isNoContent());

        org.junit.jupiter.api.Assertions.assertTrue(session.session().isInvalid(),
                "logout must invalidate the servlet session behind ll_session");
    }
}
