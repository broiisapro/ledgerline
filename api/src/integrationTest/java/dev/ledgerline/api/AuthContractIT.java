package dev.ledgerline.api;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The auth HTTP surface's contract coverage (FR-1.27): the three operations no other test validates
 * end to end — {@code POST /auth/login}, {@code GET /auth/me} and {@code POST /auth/logout} — are
 * driven through a full browser-like session so both the request and the response are checked
 * against {@code openapi/ledgerline.yaml}.
 */
@AutoConfigureMockMvc
class AuthContractIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void loginMeAndLogoutMatchTheContract() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        MvcResult login = mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + merchant.email() + "\",\"password\":\""
                                + merchant.password() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.email").value(merchant.email()))
                .andExpect(jsonPath("$.merchant.id").value(merchant.merchantId().value()))
                .andExpect(ContractValidation.valid())
                .andReturn();

        MockHttpSession session = (MockHttpSession) login.getRequest().getSession(false);
        // the CSRF token materializes on the first request that reads it; the cookie is what the
        // contract's sessionCookie scheme looks for, so the request validator sees the session too
        MvcResult me = mockMvc.perform(get("/auth/me")
                        .session(session)
                        .cookie(new Cookie("ll_session", session.getId())))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andReturn();
        AuthTestSupport.LoggedIn loggedIn =
                new AuthTestSupport.LoggedIn(session, me.getResponse().getHeader("X-CSRF-Token"));

        mockMvc.perform(withSession(post("/auth/logout"), loggedIn))
                .andExpect(status().isNoContent())
                .andExpect(ContractValidation.valid());
    }
}
