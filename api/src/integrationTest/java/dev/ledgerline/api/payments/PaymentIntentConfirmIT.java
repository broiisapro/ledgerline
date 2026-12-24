package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.api.support.LogCapture;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.FeeCalculator;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Posting;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Confirming a payment over HTTP with the embedded simulator: approval and the PENDING capture entry
 * (gross receivable, merchant balance net of fee, fee revenue), decline, unknown outcome,
 * {@code test_mode_only}, the JPY exponent, the deterministic processor key, byte-identical replay
 * and the reduction of a PAN to brand and last four.
 */
@AutoConfigureMockMvc
class PaymentIntentConfirmIT extends PostgresIT {

    @RegisterExtension
    final LogCapture logs = new LogCapture();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private LedgerEntries entries;

    @Test
    void confirmSucceedsPostsTheCaptureEntryAndPublishesTheEvent() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = createIntent(merchant, 10000, "CAD");

        MvcResult result = mockMvc.perform(confirm(merchant, id, uniqueKey(), "pm_test_visa"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("succeeded"))
                .andExpect(jsonPath("$.payment_method.brand").value("visa"))
                .andExpect(jsonPath("$.payment_method.last4").value("4242"))
                .andExpect(jsonPath("$.processor_ref").isNotEmpty())
                .andReturn();
        assertEquals("succeeded", JsonPath.read(result.getResponse().getContentAsString(), "$.state"));

        Record intent = intentRow(id);
        assertEquals(320L, intent.get(PAYMENT_INTENTS.FEE_MINOR),
                "10000 at 290 bps + 30 is 320 (the issue's smoke expectation)");
        assertEquals(10000L, intent.get(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR));
        assertEquals("approved", intent.get(PAYMENT_INTENTS.PROCESSOR_OUTCOME));
        assertNotNull(intent.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID));

        Record attempt = attemptRows(id, "charge").getFirst();
        assertEquals("approved", attempt.get(PROCESSOR_ATTEMPTS.OUTCOME));
        assertEquals(id + ":attempt_1", attempt.get(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY),
                "the processor key is deterministic");
        assertNotNull(attempt.get(PROCESSOR_ATTEMPTS.PROCESSOR_REF));
        assertNotNull(attempt.get(PROCESSOR_ATTEMPTS.COMPLETED_AT));

        FeeCalculator.Split split = FeeCalculator.split(10000, 290, 30);
        assertEquals(split.grossMinor(), split.feeMinor() + split.netMinor());
        EntryId captureEntryId = new EntryId(intent.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID));
        List<Posting> postings = entryPostings(merchant.merchantId(), captureEntryId);
        assertEquals(EntryType.PAYMENT_CAPTURE, entryType(captureEntryId));
        assertEquals(3, postings.size());
        assertEquals(split.feeMinor(), -postingFor(merchant.merchantId(), postings, "fee_revenue", "CAD"));
        assertEquals(split.netMinor(), -postingFor(merchant.merchantId(), postings, "merchant_balance", "CAD"));
        assertEquals(10000L, postingFor(merchant.merchantId(), postings, "processor_receivable", "CAD"));
        assertTrue(postings.stream().allMatch(posting -> posting.layer() == Layer.PENDING),
                "the capture is a PENDING-layer entry: " + postings);

        Balances receivable = balance(merchant.merchantId(), "processor_receivable", "CAD");
        assertEquals(10000L, receivable.pending(), "the receivable carries the gross while PENDING");
        assertEquals(0L, receivable.available(), "funds become available only after settlement");
        Balances balance = balance(merchant.merchantId(), "merchant_balance", "CAD");
        assertEquals(split.netMinor(), balance.pending());
        assertEquals(0L, balance.available());

        var events = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(id).and(OUTBOX_EVENTS.TYPE.eq("payment_intent.succeeded")))
                .fetch();
        assertEquals(1, events.size(), "exactly one succeeded event in the same transaction");
        assertEquals("succeeded", JsonPath.read(events.getFirst().get(OUTBOX_EVENTS.API_OBJECT).data(), "$.state"));
    }

    @Test
    void replayingTheConfirmIsByteIdenticalAndChargesOnce() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = createIntent(merchant, 10000, "CAD");
        String key = uniqueKey();

        MvcResult first = mockMvc.perform(confirm(merchant, id, key, "pm_test_visa"))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult replayed = mockMvc.perform(confirm(merchant, id, key, "pm_test_visa"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("succeeded"))
                .andReturn();

        assertEquals("true", replayed.getResponse().getHeader("Idempotent-Replayed"));
        assertEquals(first.getResponse().getContentAsString(), replayed.getResponse().getContentAsString(),
                "a replay is the stored bytes, not a re-rendered response");
        assertEquals(1, attemptRows(id, "charge").size(), "a replay never reaches the processor again");
        assertEquals(1, captureEntryCount(id), "a replay never posts a second capture entry");
    }

    @Test
    void aDeclineAnswersFailedWithTheDeclineCodeAndNoEntry() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = createIntent(merchant, 10000, "CAD");

        mockMvc.perform(confirm(merchant, id, uniqueKey(), "pm_test_decline_generic"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("failed"))
                .andExpect(jsonPath("$.failure_code").value("card_declined"));

        Record intent = intentRow(id);
        assertEquals("declined", intent.get(PAYMENT_INTENTS.PROCESSOR_OUTCOME));
        assertNull(intent.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID));
        assertEquals(0, captureEntryCount(id));
        assertEquals("declined", attemptRows(id, "charge").getFirst().get(PROCESSOR_ATTEMPTS.OUTCOME));
        assertEquals(0, dsl.fetchCount(OUTBOX_EVENTS,
                OUTBOX_EVENTS.AGGREGATE_ID.eq(id).and(OUTBOX_EVENTS.TYPE.eq("payment_intent.succeeded"))));
        assertEquals(1, dsl.fetchCount(OUTBOX_EVENTS,
                OUTBOX_EVENTS.AGGREGATE_ID.eq(id).and(OUTBOX_EVENTS.TYPE.eq("payment_intent.failed"))));
    }

    @Test
    void anUnknownOutcomeStaysProcessingAndEntersTheRecoveryQueue() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = createIntent(merchant, 10000, "CAD");

        mockMvc.perform(confirm(merchant, id, uniqueKey(), "pm_test_timeout"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("processing"));

        Record intent = intentRow(id);
        assertEquals("unknown", intent.get(PAYMENT_INTENTS.PROCESSOR_OUTCOME));
        Record attempt = attemptRows(id, "charge").getFirst();
        assertEquals("unknown", attempt.get(PROCESSOR_ATTEMPTS.OUTCOME));
        assertEquals("timeout", attempt.get(PROCESSOR_ATTEMPTS.ERROR_CLASS));
        assertNotNull(attempt.get(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT),
                "an unknown attempt is due for the recovery worker");
        assertNull(attempt.get(PROCESSOR_ATTEMPTS.COMPLETED_AT));
        assertEquals(0, captureEntryCount(id), "no entry before the outcome is known");
    }

    @Test
    void nonAllowlistedPaymentMethodsAreTestModeOnlyAndAMalformedPanIsABadRequest() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = createIntent(merchant, 1000, "CAD");

        mockMvc.perform(confirmRaw(merchant, id, uniqueKey(),
                        "{\"payment_method\":\"4111111111111111\",\"card_exp_month\":12,\"card_exp_year\":2028,"
                                + "\"card_cvc\":\"123\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("test_mode_only"));

        mockMvc.perform(confirm(merchant, id, uniqueKey(), "pm_test_not_a_token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("test_mode_only"));

        mockMvc.perform(confirmRaw(merchant, id, uniqueKey(), "{\"payment_method\":\"4242424242424242\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));

        assertEquals(0, attemptRows(id, "charge").size(), "no attempt exists for a rejected payment method");
    }

    @Test
    void jpyConfirmUsesTheZeroExponentAndTheFeeCalculator() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context)
                .newMerchant(CurrencyCode.CAD, CurrencyCode.JPY);
        String id = createIntent(merchant, 1000, "JPY");

        mockMvc.perform(confirm(merchant, id, uniqueKey(), "pm_test_visa"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("succeeded"));

        long expectedFee = FeeCalculator.feeMinor(1000, 290, 30);
        assertEquals(59L, expectedFee, "JPY has exponent 0, but the fee math is minor units either way");
        assertEquals(expectedFee, intentRow(id).get(PAYMENT_INTENTS.FEE_MINOR));
        assertEquals(1000L - expectedFee, balance(merchant.merchantId(), "merchant_balance", "JPY").pending());
    }

    @Test
    void anAllowlistedPanIsReducedToBrandAndLast4AndNeverLogged() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = createIntent(merchant, 1000, "CAD");
        String pan = "4242424242424242";

        mockMvc.perform(confirmRaw(merchant, id, uniqueKey(),
                        "{\"payment_method\":\"" + pan + "\",\"card_exp_month\":12,\"card_exp_year\":2028,"
                                + "\"card_cvc\":\"321\"}"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("succeeded"))
                .andExpect(jsonPath("$.payment_method.last4").value("4242"));

        Record intent = intentRow(id);
        assertEquals("visa", intent.get(PAYMENT_INTENTS.PM_BRAND));
        assertEquals("4242", intent.get(PAYMENT_INTENTS.PM_LAST4));
        assertEquals(12, intent.get(PAYMENT_INTENTS.PM_EXP_MONTH));
        assertEquals(2028, intent.get(PAYMENT_INTENTS.PM_EXP_YEAR));

        // the capture may legitimately be empty when the application context is already warm, so
        // the reduction assertions above (row columns) are the positive proof and this is the guard
        assertTrue(logs.text().lines().noneMatch(line -> line.contains(pan)),
                "the PAN must never reach a log line");
    }

    @Test
    void confirmingASucceededIntentIsAConflictWithTheAllowedActions() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = createIntent(merchant, 1000, "CAD");
        mockMvc.perform(confirm(merchant, id, uniqueKey(), "pm_test_visa"))
                .andExpect(status().isOk());

        mockMvc.perform(confirm(merchant, id, uniqueKey(), "pm_test_visa"))
                .andExpect(status().isConflict())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"))
                .andExpect(jsonPath("$.current_state").value("succeeded"))
                .andExpect(jsonPath("$.allowed_actions", hasSize(3)));
    }

    private String createIntent(AuthTestSupport.NewMerchant merchant, long amountMinor, String currency)
            throws Exception {
        String body = mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"" + currency + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder confirm(
            AuthTestSupport.NewMerchant merchant, String id, String key, String paymentMethod) {
        return confirmRaw(merchant, id, key, "{\"payment_method\":\"" + paymentMethod + "\"}");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder confirmRaw(
            AuthTestSupport.NewMerchant merchant, String id, String key, String content) {
        return post("/v1/payment_intents/" + id + "/confirm")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(content);
    }

    private Record intentRow(String id) {
        Record row = dsl.selectFrom(PAYMENT_INTENTS).where(PAYMENT_INTENTS.ID.eq(id)).fetchOne();
        assertNotNull(row, "intent " + id + " must exist");
        return row;
    }

    private List<Record> attemptRows(String objectId, String kind) {
        return dsl.selectFrom(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(objectId).and(PROCESSOR_ATTEMPTS.KIND.eq(kind)))
                .orderBy(PROCESSOR_ATTEMPTS.ATTEMPT_NO.asc())
                .fetch();
    }

    private int captureEntryCount(String intentId) {
        return dsl.fetchCount(JOURNAL_ENTRIES,
                org.jooq.impl.DSL.field("{0}->>'payment_intent_id'", String.class, JOURNAL_ENTRIES.METADATA)
                        .eq(intentId));
    }

    private EntryType entryType(EntryId id) {
        return EntryType.valueOf(dsl.select(JOURNAL_ENTRIES.TYPE)
                .from(JOURNAL_ENTRIES)
                .where(JOURNAL_ENTRIES.ID.eq(id.value()))
                .fetchOne(JOURNAL_ENTRIES.TYPE));
    }

    private List<Posting> entryPostings(MerchantId merchant, EntryId id) {
        return entries.find(merchant, id)
                .orElseThrow(() -> new AssertionError("no entry " + id))
                .postings();
    }

    private long postingFor(MerchantId merchant, List<Posting> postings, String accountCode, String currency) {
        Account account = accounts.findByCode(merchant, accountCode, CurrencyCode.valueOf(currency))
                .orElseThrow(() -> new AssertionError("no account " + accountCode));
        return postings.stream()
                .filter(posting -> posting.accountId().equals(account.id()))
                .mapToLong(Posting::amountMinor)
                .sum();
    }

    private Balances balance(MerchantId merchant, String accountCode, String currency) {
        Account account = accounts.findByCode(merchant, accountCode, CurrencyCode.valueOf(currency))
                .orElseThrow(() -> new AssertionError("no account " + accountCode));
        return ledgers.forMerchant(merchant).balances(account.id());
    }

    private static String uniqueKey() {
        return "ik-" + UUID.randomUUID();
    }
}
