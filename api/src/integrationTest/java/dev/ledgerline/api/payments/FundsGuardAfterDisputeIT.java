package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.disputes.DisputeEventListener;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The Wave 2 finding behind issue #122 (decision K37): {@code dispute.opened} drives
 * {@code processor_receivable} negative with a forced debit, and the next capture debits that same
 * receivable in the PENDING layer. The old funds guard rejected the capture because the after-state
 * was below the floor, even though the entry changed nothing, so the confirm answered 500. This is
 * the regression: the same merchant confirms a second intent after the dispute, over HTTP, and the
 * books still reconcile.
 */
@AutoConfigureMockMvc
class FundsGuardAfterDisputeIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DisputeEventListener disputes;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
    }

    @Test
    void confirmingAfterADisputeDroveTheReceivableNegativeSucceeds() throws Exception {
        String disputed = confirmedIntent(10_000);
        String disputeRef = "dp_guard_" + UUID.randomUUID();
        apply(new ProcessorEvent("evt_" + disputeRef, "dispute.opened", clock.instant(), Map.of(
                "object_id", disputed,
                "processor_ref", disputeRef,
                "charge_ref", "ch_guard_regression",
                "amount_minor", 10_000L,
                "currency", "CAD")));

        assertTrue(posted("processor_receivable") < 0,
                "the forced dispute debit must leave the receivable below zero");

        int capturesBefore = dsl.fetchCount(JOURNAL_ENTRIES,
                JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.merchantId().value())
                        .and(JOURNAL_ENTRIES.TYPE.eq("PAYMENT_CAPTURE")));
        String second = createIntent(5_000);
        mockMvc.perform(post("/v1/payment_intents/" + second + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"pm_test_visa\"}"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("succeeded"));

        assertEquals(capturesBefore + 1, dsl.fetchCount(JOURNAL_ENTRIES,
                JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.merchantId().value())
                        .and(JOURNAL_ENTRIES.TYPE.eq("PAYMENT_CAPTURE"))),
                "the second capture was posted");
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());
    }

    private String confirmedIntent(long amountMinor) throws Exception {
        String intentId = createIntent(amountMinor);
        mockMvc.perform(post("/v1/payment_intents/" + intentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"pm_test_visa\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("succeeded"));
        return intentId;
    }

    private String createIntent(long amountMinor) throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"CAD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(created.getResponse().getContentAsString(), "$.id");
    }

    private void apply(ProcessorEvent event) {
        transactions.inTransaction(() -> disputes.apply(event));
    }

    private long posted(String code) {
        MerchantId merchantId = merchant.merchantId();
        Account account = accounts.findByCode(merchantId, code, CurrencyCode.CAD)
                .orElseThrow(() -> new AssertionError("no " + code + " account"));
        return ledgers.forMerchant(merchantId).balances(account.id()).posted();
    }
}
