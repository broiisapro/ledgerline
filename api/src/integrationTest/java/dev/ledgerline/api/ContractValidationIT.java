package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlassian.oai.validator.mockmvc.OpenApiMatchers.OpenApiValidationException;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Proves the negative case of {@link ContractValidation}: an exchange the contract does not
 * describe fails the matcher. The {@code 501} stub responses are the easiest documented violation
 * available before the first real controllers land (issue #25); the positive case is exercised by
 * every controller IT that adds {@code .andExpect(ContractValidation.valid())}.
 */
@AutoConfigureMockMvc
class ContractValidationIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void theValidatorFailsAnExchangeThatViolatesTheContract() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        MvcResult result = mockMvc.perform(get("/v1/reconciliation/runs")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isNotImplemented())
                .andReturn();

        OpenApiValidationException failure = assertThrows(OpenApiValidationException.class,
                () -> ContractValidation.valid().match(result));

        assertFalse(failure.getValidationReport().getMessages().isEmpty(),
                "the report must name the violation so the test output is actionable");
    }
}
