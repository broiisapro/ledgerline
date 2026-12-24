package dev.ledgerline.api.payments;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PiState;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Another {@link PaymentsListQuery} bean takes the place of the default one, and
 * {@code GET /v1/payment_intents} serves its page.
 *
 * <p>The replacement is declared in a configuration that Spring reads after the application's own.
 * That is the order in which a default declared next to the other payment beans would be registered
 * as well, so this also proves that the default waits for every replacement.
 */
@AutoConfigureMockMvc
class PaymentsListQueryReplacementIT extends PostgresIT {

    private static final Instant CREATED = Instant.parse("2027-01-15T10:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private RecordingQuery replacement;

    @Test
    void theReplacementIsTheOnlyQueryAndItsPageIsServed() throws Exception {
        assertEquals(1, context.getBeansOfType(PaymentsListQuery.class).size(), "the default must step aside");
        assertSame(replacement, context.getBean(PaymentsListQuery.class));
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(get("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("status", "succeeded")
                        .param("currency", "CAD")
                        .param("q", "order")
                        .param("cursor", "pi_cursor")
                        .param("limit", "7"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].id").value(RecordingQuery.INTENT_ID))
                .andExpect(jsonPath("$.next_cursor").value(RecordingQuery.INTENT_ID));

        assertEquals(new Call(merchant.merchantId(),
                new PaymentIntents.Filter(Optional.of(PiState.SUCCEEDED), Optional.of(CurrencyCode.CAD),
                        Optional.empty(), Optional.empty(), Optional.of("order")),
                Cursor.of("pi_cursor"), 7), replacement.lastCall);
    }

    private record Call(MerchantId merchant, PaymentIntents.Filter filter, Cursor cursor, int limit) {
    }

    /** Answers one fixed intent that is not in the database, and remembers what it was asked. */
    static class RecordingQuery implements PaymentsListQuery {

        static final String INTENT_ID = "pi_00000000000000000000000001";

        private volatile Call lastCall;

        @Override
        public Page<PaymentIntent> list(MerchantId merchant, PaymentIntents.Filter filter, Cursor cursor, int limit) {
            lastCall = new Call(merchant, filter, cursor, limit);
            PaymentIntent intent = new PaymentIntent(INTENT_ID, merchant, 4200, CurrencyCode.CAD, "from the replacement",
                    PiState.SUCCEEDED, null, null, null, null, null, null, null, null, 0, 0, 0, null, null, null,
                    Map.of(), 1, CREATED, CREATED);
            return Page.of(List.of(intent), Cursor.of(INTENT_ID));
        }
    }

    @TestConfiguration
    static class Replacement {

        @Bean
        RecordingQuery recordingQuery() {
            return new RecordingQuery();
        }
    }
}
