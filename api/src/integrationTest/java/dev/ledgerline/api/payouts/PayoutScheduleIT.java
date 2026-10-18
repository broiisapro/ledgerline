package dev.ledgerline.api.payouts;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The payout schedule of FR-1.16 (issue #91): a new merchant starts {@code manual}, a daily
 * schedule carries its UTC hour, a manual schedule carries none, and every request and response is
 * validated against the committed contract. Cross-merchant isolation is a read of the merchant's
 * own row, so another merchant's schedule is simply not visible.
 */
@AutoConfigureMockMvc
class PayoutScheduleIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @Test
    void aNewMerchantStartsWithAManualSchedule() throws Exception {
        mockMvc.perform(get("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("manual"))
                .andExpect(jsonPath("$.hour_utc").doesNotExist())
                .andExpect(jsonPath("$.updated_at").exists())
                .andExpect(ContractValidation.valid());
    }

    @Test
    void aDailyScheduleRoundTripsItsUtcHour() throws Exception {
        mockMvc.perform(put("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"daily\",\"hour_utc\":6}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("daily"))
                .andExpect(jsonPath("$.hour_utc").value(6))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("daily"))
                .andExpect(jsonPath("$.hour_utc").value(6))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void switchingBackToManualDropsTheHour() throws Exception {
        putSchedule("{\"mode\":\"daily\",\"hour_utc\":6}");

        putSchedule("{\"mode\":\"manual\"}");
        mockMvc.perform(get("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("manual"))
                .andExpect(jsonPath("$.hour_utc").doesNotExist())
                .andExpect(ContractValidation.valid());
    }

    @Test
    void anInvalidScheduleIsRejectedAndChangesNothing() throws Exception {
        reject("{\"mode\":\"daily\"}", "a daily payout schedule needs hour_utc between 0 and 23");
        // the request itself is off-contract, so only the response is validated here
        rejectWithoutRequestValidation("{\"mode\":\"daily\",\"hour_utc\":24}", "23");
        reject("{\"mode\":\"manual\",\"hour_utc\":6}", "must not carry hour_utc");
        rejectWithoutRequestValidation("{\"mode\":\"weekly\"}", "mode must be");

        mockMvc.perform(get("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("manual"));
    }

    @Test
    void anotherMerchantKeepsItsOwnSchedule() throws Exception {
        AuthTestSupport.NewMerchant other = AuthTestSupport.from(context).newMerchant();
        putSchedule("{\"mode\":\"daily\",\"hour_utc\":3}");

        mockMvc.perform(get("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, other.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("manual"))
                .andExpect(jsonPath("$.hour_utc").doesNotExist());
    }

    @Test
    void aSessionClientUpdatesWithCsrfAndWithoutItFails() throws Exception {
        AuthTestSupport support = AuthTestSupport.from(context);
        AuthTestSupport.LoggedIn session = support.login(mockMvc, merchant);

        mockMvc.perform(AuthTestSupport.withSession(put("/v1/payout_schedule")
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"daily\",\"hour_utc\":9}"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("daily"))
                .andExpect(jsonPath("$.hour_utc").value(9))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(put("/v1/payout_schedule")
                        .session(session.session())
                        .cookie(session.sessionCookie())
                        .cookie(session.csrfCookie())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"manual\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("csrf_token_invalid"));
    }

    private void putSchedule(String body) throws Exception {
        mockMvc.perform(put("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid());
    }

    private void reject(String body, String detailPart) throws Exception {
        mockMvc.perform(put("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(detailPart)))
                .andExpect(ContractValidation.valid());
    }

    private void rejectWithoutRequestValidation(String body, String detailPart) throws Exception {
        mockMvc.perform(put("/v1/payout_schedule")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(detailPart)));
    }

    private static String key() {
        return "ik-" + UUID.randomUUID();
    }
}
