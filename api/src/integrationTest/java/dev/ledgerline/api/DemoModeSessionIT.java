package dev.ledgerline.api;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Decision K26: {@code demo_mode} on the contract's {@code Session} reflects the API's demo-mode
 * flag ({@code LEDGERLINE_DEMO_MODE}, bound as {@code ledgerline.sim.enabled}). The default-false
 * case is asserted by {@link SessionAuthenticationIT}; this class turns the flag on. The property
 * source matches {@code DemoModeIT} so the demo suites share one cached context (decision K28), and
 * allows HTTP webhook URLs because a demo epoch registers its embedded sink locally (issue #158).
 */
@TestPropertySource(properties = {
        "ledgerline.sim.enabled=true",
        "ledgerline.webhooks.allow-insecure-urls=true"
})
@AutoConfigureMockMvc
class DemoModeSessionIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void sessionReportsDemoModeWhenTheApiRunsInDemoMode() throws Exception {
        AuthTestSupport auth = AuthTestSupport.from(context);
        AuthTestSupport.NewMerchant merchant = auth.newMerchant();
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);

        mockMvc.perform(withSession(get("/auth/me"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.demo_mode").value(true))
                .andExpect(ContractValidation.valid());
    }
}
