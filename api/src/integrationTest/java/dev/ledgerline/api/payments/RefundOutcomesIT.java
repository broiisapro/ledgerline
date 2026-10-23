package dev.ledgerline.api.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.processor.EmbeddedProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.http.SimProperties;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The refund lifecycle of decision K38, over HTTP and validated against the contract for each
 * outcome: a processor approval makes the refund {@code succeeded} with its PENDING entry, a
 * decline makes it {@code failed} with a {@code failure_code} and releases the reservation, and an
 * unknown answer leaves it {@code pending} with the reservation kept.
 *
 * <p>A scripted client wraps the real embedded engine and can force the refund answer for one test;
 * charges always go to the engine, so the confirmed intent is a genuine charge.
 */
@AutoConfigureMockMvc
@Import(RefundOutcomesIT.ScriptedRefunds.class)
class RefundOutcomesIT extends RefundTestBase {

    private static final AtomicReference<ProcessorClient.RefundOutcome> FORCED_REFUND = new AtomicReference<>();

    @TestConfiguration(proxyBeanMethods = false)
    static class ScriptedRefunds {

        @Bean
        @Primary
        ProcessorClient scriptedRefundProcessorClient(Clock clock, SimProperties simProperties) {
            return new ScriptedProcessorClient(new EmbeddedProcessorClient(
                    SimulatedProcessorEngine.withBundledTestCards(simProperties.toSimulationConfig(), clock)));
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        FORCED_REFUND.set(null);
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
    }

    @Test
    void anApprovedRefundBecomesSucceededAndCarriesItsEntry() throws Exception {
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);

        String refundId = JsonPath.read(mockMvc.perform(createRefund(intentId, 2_500))
                        .andExpect(status().isCreated())
                        .andExpect(ContractValidation.valid())
                        .andExpect(jsonPath("$.status").value("succeeded"))
                        .andExpect(jsonPath("$.entry_id").isNotEmpty())
                        .andReturn().getResponse().getContentAsString(), "$.id");

        mockMvc.perform(get("/v1/refunds/{id}", refundId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.status").value("succeeded"))
                .andExpect(jsonPath("$.payment_intent").value(intentId));

        assertEquals("succeeded", refunds.require(merchant.merchantId(), refundId).status());
        assertNotNull(refunds.require(merchant.merchantId(), refundId).entryId(),
                "the approved refund's PENDING entry exists");
    }

    @Test
    void aDeclinedRefundBecomesFailedAndReleasesTheReservation() throws Exception {
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
        FORCED_REFUND.set(new ProcessorClient.RefundOutcome.Declined("do_not_honor"));

        mockMvc.perform(createRefund(intentId, 2_500))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.status").value("failed"))
                .andExpect(jsonPath("$.failure_code").value("do_not_honor"))
                .andExpect(jsonPath("$.entry_id").doesNotExist());

        PaymentIntent intent = intents.require(merchant.merchantId(), intentId);
        assertEquals(PiState.SUCCEEDED, intent.state(), "a declined refund does not move the intent");
        assertEquals(0, intent.amountRefundedMinor(), "the reservation was released");
    }

    @Test
    void anUnknownRefundStaysPendingWithTheReservation() throws Exception {
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
        FORCED_REFUND.set(new ProcessorClient.RefundOutcome.Unknown("timeout"));

        mockMvc.perform(createRefund(intentId, 2_500))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.status").value("pending"))
                .andExpect(jsonPath("$.failure_code").doesNotExist());

        assertEquals(2_500, intents.require(merchant.merchantId(), intentId).amountRefundedMinor(),
                "an unknown outcome keeps the reservation: the refund may exist at the rail");
    }

    private MockHttpServletRequestBuilder createRefund(String intentId, long amountMinor) {
        return post("/v1/refunds")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":" + amountMinor + "}");
    }

    /** The scripted client: charges and lookups go to the embedded engine, refunds may be forced. */
    private static final class ScriptedProcessorClient implements ProcessorClient {

        private final ProcessorClient delegate;

        private ScriptedProcessorClient(ProcessorClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ChargeOutcome charge(ChargeRequest request, String processorIdempotencyKey) {
            return delegate.charge(request, processorIdempotencyKey);
        }

        @Override
        public RefundOutcome refund(String chargeRef, long amountMinor, CurrencyCode currency,
                                    String processorIdempotencyKey) {
            RefundOutcome forced = FORCED_REFUND.get();
            return forced != null ? forced : delegate.refund(chargeRef, amountMinor, currency, processorIdempotencyKey);
        }

        @Override
        public Optional<ChargeStatus> lookup(String processorIdempotencyKey) {
            return delegate.lookup(processorIdempotencyKey);
        }

        @Override
        public PayoutOutcome payout(PayoutRequest request, String processorIdempotencyKey) {
            return delegate.payout(request, processorIdempotencyKey);
        }

        @Override
        public EventPage events(String afterCursor, int limit) {
            return delegate.events(afterCursor, limit);
        }

        @Override
        public SettlementFile settlement(LocalDate businessDateUtc) {
            return delegate.settlement(businessDateUtc);
        }
    }
}
