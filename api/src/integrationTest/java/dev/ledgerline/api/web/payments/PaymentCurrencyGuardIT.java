package dev.ledgerline.api.web.payments;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The create-time currency guard: a payment intent can only be created in a currency the merchant's
 * chart of accounts covers. Without it the intent is accepted and its confirm fails in the ledger
 * with "no merchant_balance account in JPY", which the fuzzer reported as a 500 (FR-1.27).
 */
@AutoConfigureMockMvc
class PaymentCurrencyGuardIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void aCurrencyTheMerchantDoesNotHaveIs400() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);

        mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik_" + UUID.randomUUID().toString().replace("-", ""))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":100,\"currency\":\"JPY\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void anEnabledCurrencyStillCreatesAnIntent() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);

        mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik_" + UUID.randomUUID().toString().replace("-", ""))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":100,\"currency\":\"CAD\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("requires_payment_method"))
                .andExpect(ContractValidation.valid());
    }
}
