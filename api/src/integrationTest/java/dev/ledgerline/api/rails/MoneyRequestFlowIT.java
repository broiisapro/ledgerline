package dev.ledgerline.api.rails;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.iso20022.InterbankTransfer;
import dev.ledgerline.api.iso20022.Pacs008;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.processor.EmbeddedProcessorEngine;
import dev.ledgerline.api.rails.MoneyRequests.NewMoneyRequest;
import dev.ledgerline.api.rails.RailClient.RailStatus;
import dev.ledgerline.api.rails.RailClient.State;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Money;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.rail.RailEngine;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Money requests from the API to the simulated rail and back: every way a request can end, what it
 * books, which event it writes, and that repeating any step books nothing twice. The tests call
 * {@link MoneyRequestRail#followUp} themselves instead of waiting for the worker.
 */
@AutoConfigureMockMvc
class MoneyRequestFlowIT extends PostgresIT {

    private static final long SEED = 20261017L;
    private static final long AMOUNT = 2_500;

    @DynamicPropertySource
    static void demoModeWithoutTheWorker(DynamicPropertyRegistry registry) {
        registry.add("ledgerline.sim.enabled", () -> true);
        registry.add("ledgerline.rail.worker.enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MoneyRequests requests;

    @Autowired
    private MoneyRequestRail rail;

    @Autowired
    private EmbeddedRailEngine embeddedRail;

    @Autowired
    private EmbeddedProcessorEngine embeddedProcessor;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private Clock clock;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @AfterEach
    void clearFaults() {
        faults(FaultInjection.clean(SEED));
    }

    @Test
    void aCreatedRequestIsOnTheRailAndRepeatingTheCallAsksThePayerOnce() throws Exception {
        String key = key();
        String body = body("payer@example.test", clock.instant().plusSeconds(3_600));

        MvcResult created = create(body, key)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.merchant_id").value(merchant.merchantId().value()))
                .andExpect(jsonPath("$.payer_handle").value("payer@example.test"))
                .andExpect(jsonPath("$.amount_minor").value(AMOUNT))
                .andExpect(jsonPath("$.currency").value("CAD"))
                .andExpect(jsonPath("$.memo").value("Invoice 7, päid"))
                .andExpect(jsonPath("$.status").value("requested"))
                .andExpect(jsonPath("$.resolved_at").doesNotExist())
                .andExpect(ContractValidation.valid())
                .andReturn();
        String id = id(created);

        create(body, key)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(result -> assertThat(text(result)).isEqualTo(text(created)));

        assertThat(count("select count(*) from money_requests where merchant_id = ?", merchantId())).isOne();
        assertThat(eventsOf(id)).containsExactly("money_request.created");
        RailEngine.MoneyRequest onTheRail = engine().byIdempotencyKey(id + ":attempt_1").orElseThrow();
        read(id)
                .andExpect(jsonPath("$.status").value("requested"))
                .andExpect(jsonPath("$.rail_ref").value(onTheRail.railRef()));
        assertThat(onTheRail.payerHandle()).isEqualTo("payer@example.test");
        assertThat(onTheRail.amountMinor()).isEqualTo(AMOUNT);
    }

    @Test
    void anAcceptedRequestCreditsTheMerchantOnceAsPending() throws Exception {
        String id = createRequest();

        payer("accept", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.money_request_id").value(id))
                .andExpect(jsonPath("$.status").value("accepted"))
                .andExpect(ContractValidation.valid());
        read(id).andExpect(jsonPath("$.status").value("requested"));
        rail.followUp();

        MvcResult accepted = read(id)
                .andExpect(jsonPath("$.status").value("accepted"))
                .andExpect(jsonPath("$.entry_id").exists())
                .andExpect(jsonPath("$.posted_entry_id").doesNotExist())
                .andExpect(jsonPath("$.resolved_at").exists())
                .andReturn();
        assertBooked(1);

        // the worker, a second worker and a late answer all report the same outcome again
        rail.followUp();
        requests.applyNow(id, statusOnTheRail(id));
        requests.applyNow(id, statusOnTheRail(id));

        assertBooked(1);
        assertThat(eventsOf(id)).containsExactly("money_request.created", "money_request.accepted");
        read(id).andExpect(result -> assertThat(text(result)).isEqualTo(text(accepted)));
        assertThat(jdbc.queryForList("select a.code || ' ' || p.amount_minor || ' ' || p.layer from postings p"
                        + " join accounts a on a.id = p.account_id where p.entry_id = ? order by 1", String.class,
                (String) JsonPath.read(text(accepted), "$.entry_id")))
                .containsExactly("merchant_balance -" + AMOUNT + " PENDING", "rail_clearing " + AMOUNT + " PENDING");
    }

    @Test
    void theAcceptedEventCarriesTheRequestAsTheApiReturnsIt() throws Exception {
        String id = createRequest();
        engine().accept(railRef(id));
        rail.followUp();

        String event = jdbc.queryForObject("select api_object::text from outbox_events where aggregate_id = ?"
                + " and type = 'money_request.accepted'", String.class, id);

        assertThat((Object) JsonPath.read(event, "$")).isEqualTo(JsonPath.read(text(read(id).andReturn()), "$"));
    }

    @Test
    void aDeclinedRequestBooksNothing() throws Exception {
        String id = createRequest();

        payer("decline", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("declined"))
                .andExpect(jsonPath("$.decline_code").value("payer_declined"))
                .andExpect(ContractValidation.valid());
        rail.followUp();
        rail.followUp();

        read(id)
                .andExpect(jsonPath("$.status").value("declined"))
                .andExpect(jsonPath("$.decline_code").value("payer_declined"))
                .andExpect(jsonPath("$.entry_id").doesNotExist());
        assertBooked(0);
        assertThat(eventsOf(id)).containsExactly("money_request.created", "money_request.declined");
    }

    @Test
    void anAcceptanceThePayersBankRefusesIsADecline() throws Exception {
        String id = createRequest();
        faults(new FaultInjection(1, 0, 0, 0, 0, 0, 0, 0, 0, SEED));

        payer("accept", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("declined"))
                .andExpect(jsonPath("$.decline_code").exists())
                .andExpect(ContractValidation.valid());
        rail.followUp();

        read(id).andExpect(jsonPath("$.status").value("declined"));
        assertBooked(0);
    }

    @Test
    void anUnansweredRequestExpires() throws Exception {
        Instant expiresAt = clock.instant().plusMillis(1_500);
        String id = id(create(body("payer@example.test", expiresAt), key())
                .andExpect(status().isCreated()).andReturn());

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            rail.followUp();
            read(id).andExpect(jsonPath("$.status").value("expired"));
        });

        payer("accept", id).andExpect(status().isConflict());
        rail.followUp();
        assertBooked(0);
        assertThat(eventsOf(id)).containsExactly("money_request.created", "money_request.expired");
    }

    @Test
    void aCancelledRequestCanNoLongerBeAccepted() throws Exception {
        String id = createRequest();
        String key = key();

        MvcResult cancelled = cancel(id, key)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("cancelled"))
                .andExpect(ContractValidation.valid())
                .andReturn();
        cancel(id, key)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(result -> assertThat(text(result)).isEqualTo(text(cancelled)));

        cancel(id, key())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"))
                .andExpect(jsonPath("$.current_state").value("cancelled"))
                .andExpect(ContractValidation.valid());
        payer("accept", id)
                .andExpect(status().isConflict())
                .andExpect(ContractValidation.valid());
        rail.followUp();
        assertBooked(0);
        assertThat(eventsOf(id)).containsExactly("money_request.created");
    }

    @Test
    void cancellingAfterThePayerAcceptedIsRefusedAndTheMoneyIsBooked() throws Exception {
        String id = createRequest();
        engine().accept(railRef(id));

        // nothing here has heard of the acceptance yet; the cancel is what finds it
        cancel(id, key())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"))
                .andExpect(jsonPath("$.current_state").value("accepted"))
                .andExpect(jsonPath("$.allowed_actions").isEmpty())
                .andExpect(ContractValidation.valid());

        assertBooked(1);
        rail.followUp();
        assertBooked(1);
        assertThat(eventsOf(id)).containsExactly("money_request.created", "money_request.accepted");
    }

    @Test
    void aCancelAndAnAcceptanceAtTheSameMomentEndOneWay() throws Exception {
        int accepted = 0;
        for (int round = 0; round < 15; round++) {
            String id = createRequest();
            String railRef = railRef(id);

            List<Integer> answers = together(List.of(
                    () -> cancel(id, key()).andReturn().getResponse().getStatus(),
                    () -> {
                        engine().accept(railRef);
                        return 0;
                    },
                    () -> {
                        rail.followUp();
                        return 0;
                    }));
            rail.followUp();

            String status = JsonPath.read(text(read(id).andReturn()), "$.status");
            assertThat(status).isEqualTo(answers.getFirst() == 200 ? "cancelled" : "accepted");
            assertThat(answers.getFirst()).isIn(200, 409);
            if (status.equals("accepted")) {
                accepted++;
            }
            assertBooked(accepted);
        }
    }

    @Test
    void theSameOutcomeAppliedAtTheSameMomentIsBookedOnce() throws Exception {
        String id = createRequest();
        engine().accept(railRef(id));
        RailStatus answer = statusOnTheRail(id);

        Callable<MoneyRequestStatus> apply = () -> requests.applyNow(id, answer).status();

        assertThat(together(List.of(apply, apply, apply, apply))).containsOnly(MoneyRequestStatus.ACCEPTED);
        assertBooked(1);
        assertThat(eventsOf(id)).containsExactly("money_request.created", "money_request.accepted");
    }

    @Test
    void aMerchantsFirstTwoAcceptancesShareTheAccountsTheyCreate() throws Exception {
        List<Callable<MoneyRequestStatus>> both = new ArrayList<>();
        for (int request = 0; request < 2; request++) {
            String id = createRequest();
            engine().accept(railRef(id));
            RailStatus answer = statusOnTheRail(id);
            both.add(() -> requests.applyNow(id, answer).status());
        }

        assertThat(together(both)).containsOnly(MoneyRequestStatus.ACCEPTED);
        assertBooked(2);
    }

    @Test
    void aLostAnswerIsSettledByLookingTheRequestUp() throws Exception {
        faults(new FaultInjection(0, 1, 0, 0, 0, 0, 0, 0, 0, SEED));
        String id = createRequest();
        read(id).andExpect(jsonPath("$.rail_ref").doesNotExist());
        payer("accept", id)
                .andExpect(status().isConflict())
                .andExpect(ContractValidation.valid());

        rail.followUp();

        String railRef = engine().byIdempotencyKey(id + ":attempt_1").orElseThrow().railRef();
        read(id).andExpect(jsonPath("$.rail_ref").value(railRef));
        engine().accept(railRef);
        rail.followUp();
        assertBooked(1);
    }

    @Test
    void aRequestThatNeverReachedTheRailIsSentByTheNextPass() throws Exception {
        // what a crash between the commit and the call leaves behind
        String id = ledgers.inRetryingTransaction(() -> requests.create(merchant.merchantId(),
                new NewMoneyRequest("payer@example.test", AMOUNT, "CAD", null, clock.instant().plusSeconds(3_600))))
                .id();
        assertThat(engine().byIdempotencyKey(id + ":attempt_1")).isEmpty();

        rail.followUp();
        rail.followUp();

        read(id)
                .andExpect(jsonPath("$.status").value("requested"))
                .andExpect(jsonPath("$.rail_ref").exists());
        cancel(id, key()).andExpect(status().isOk());
    }

    @Test
    void onlyAnAcceptedRequestIsExportedAsATransferAndOnlyToItsMerchant() throws Exception {
        String id = createRequest();
        export(id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"))
                .andExpect(jsonPath("$.current_state").value("requested"));
        engine().accept(railRef(id));
        rail.followUp();

        byte[] message = export(id)
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_XML))
                .andReturn().getResponse().getContentAsByteArray();

        InterbankTransfer transfer = Pacs008.read(message);
        assertThat(transfer.endToEndId()).isEqualTo(id);
        assertThat(transfer.transactionId()).isEqualTo(railRef(id));
        assertThat(transfer.amount()).isEqualTo(Money.of(AMOUNT, CurrencyCode.CAD));
        assertThat(transfer.creditor().account()).isEqualTo(merchantId());
        assertThat(transfer.remittance()).contains("Invoice 7, päid");
        merchant = AuthTestSupport.from(context).newMerchant();
        export(id).andExpect(status().isNotFound());
    }

    @Test
    void theListIsNewestFirstWithAStatusFilterAndPages() throws Exception {
        String first = createRequest();
        String second = createRequest();
        String third = createRequest();
        cancel(second, key()).andExpect(status().isOk());

        MvcResult page = list("?limit=2")
                .andExpect(jsonPath("$.data[*].id").value(contains(third, second)))
                .andReturn();
        String cursor = JsonPath.read(text(page), "$.next_cursor");
        list("?limit=2&cursor=" + cursor)
                .andExpect(jsonPath("$.data[*].id").value(contains(first)))
                .andExpect(jsonPath("$.next_cursor").isEmpty());
        list("?status=cancelled").andExpect(jsonPath("$.data[*].id").value(contains(second)));

        for (String refused : List.of("?status=paid", "?limit=0", "?limit=101", "?cursor=mr_unknown")) {
            mockMvc.perform(authorized(get("/v1/money_requests" + refused)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("invalid_request"));
        }
    }

    @Test
    void anotherMerchantsRequestIsNotFound() throws Exception {
        String id = createRequest();
        merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(authorized(get("/v1/money_requests/" + id)))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
        cancel(id, key())
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
        payer("accept", id)
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
        payer("decline", id).andExpect(status().isNotFound());
        list("").andExpect(jsonPath("$.data").isEmpty());
        assertThat(engine().byIdempotencyKey(id + ":attempt_1").orElseThrow().status())
                .isEqualTo(RailEngine.Status.REQUESTED);
    }

    @Test
    void aRequestTheRailCannotCarryIsRefusedAndStoresNothing() throws Exception {
        String future = clock.instant().plusSeconds(3_600).toString();
        String past = clock.instant().minusSeconds(1).toString();
        String valid = "\"payer_handle\":\"payer@example.test\",\"amount_minor\":100,\"currency\":\"CAD\"";
        for (String fields : List.of(
                valid,
                valid + ",\"expires_at\":\"" + past + "\"",
                valid + ",\"expires_at\":\"+12026-01-01T00:00:00Z\"",
                valid + ",\"expires_at\":\"tomorrow\"",
                valid + ",\"expires_at\":\"" + future + "\",\"memo\":\"" + "x".repeat(141) + "\"",
                valid + ",\"expires_at\":\"" + future + "\",\"memo\":\"zero \\u0000\"",
                valid + ",\"expires_at\":\"" + future + "\",\"memo\":\"half \\ud83d\"",
                valid.replace("100", "0") + ",\"expires_at\":\"" + future + "\"",
                valid.replace("100", "1000000000000000000") + ",\"expires_at\":\"" + future + "\"",
                valid.replace("CAD", "USD") + ",\"expires_at\":\"" + future + "\"",
                valid.replace("payer@example.test", " ") + ",\"expires_at\":\"" + future + "\"",
                valid.replace("payer@example.test", "x".repeat(255)) + ",\"expires_at\":\"" + future + "\"")) {
            create("{" + fields + "}", key())
                    .andExpect(result -> assertThat(result.getResponse().getStatus()).as(fields).isEqualTo(400))
                    .andExpect(jsonPath("$.code").value("invalid_request"));
        }
        // 140 characters, each of them two in Java's own counting
        create("{" + valid + ",\"expires_at\":\"" + future + "\",\"memo\":\"" + "💸".repeat(140) + "\"}", key())
                .andExpect(status().isCreated());
        assertThat(count("select count(*) from money_requests where merchant_id = ?", merchantId())).isOne();
    }

    /** The books after this many accepted requests: both accounts, the entries, and a clean check. */
    private void assertBooked(int accepted) throws Exception {
        assertThat(count("select count(*) from journal_entries where merchant_id = ?", merchantId()))
                .isEqualTo(accepted);
        for (String code : List.of("rail_clearing", "merchant_balance")) {
            Balances balances = accounts.findByCode(merchant.merchantId(), code, CurrencyCode.CAD)
                    .map(account -> ledgers.forMerchant(merchant.merchantId()).balances(account.id()))
                    .orElse(new Balances(0, 0, 0, 0, clock.instant()));
            assertThat(balances.posted()).as(code + " posted").isZero();
            assertThat(balances.pending()).as(code + " pending").isEqualTo(accepted * AMOUNT);
        }
        ProjectionConsistency.assertMatches(jdbc, new MerchantId(merchantId()));
        mockMvc.perform(authorized(get("/v1/ledger/integrity")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(ContractValidation.valid());
    }

    private String createRequest() throws Exception {
        return id(create(body("payer@example.test", clock.instant().plusSeconds(3_600)), key())
                .andExpect(status().isCreated())
                .andReturn());
    }

    private static String body(String payerHandle, Instant expiresAt) {
        return "{\"payer_handle\":\"" + payerHandle + "\",\"amount_minor\":" + AMOUNT
                + ",\"currency\":\"CAD\",\"memo\":\"Invoice 7, päid\",\"expires_at\":\"" + expiresAt + "\"}";
    }

    private ResultActions create(String body, String key) throws Exception {
        return mockMvc.perform(authorized(post("/v1/money_requests"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions cancel(String id, String key) throws Exception {
        return mockMvc.perform(authorized(post("/v1/money_requests/" + id + "/cancel"))
                .header("Idempotency-Key", key));
    }

    private ResultActions read(String id) throws Exception {
        return mockMvc.perform(authorized(get("/v1/money_requests/" + id)))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid());
    }

    private ResultActions export(String id) throws Exception {
        return mockMvc.perform(authorized(get("/v1/money_requests/" + id + "/pacs008"))
                .accept(MediaType.APPLICATION_XML));
    }

    private ResultActions list(String query) throws Exception {
        return mockMvc.perform(authorized(get("/v1/money_requests" + query)))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid());
    }

    /** The demo's payer, as the signed-in merchant's dashboard calls it. */
    private ResultActions payer(String action, String id) throws Exception {
        AuthTestSupport.LoggedIn session = AuthTestSupport.from(context).login(mockMvc, merchant);
        return mockMvc.perform(withSession(post("/sim-control/rail/requests/" + id + "/" + action), session));
    }

    private MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, merchant.authorization());
    }

    private RailStatus statusOnTheRail(String id) {
        RailEngine.MoneyRequest request = engine().byIdempotencyKey(id + ":attempt_1").orElseThrow();
        return new RailStatus(request.railRef(), State.valueOf(request.status().name()), request.declineCode(),
                request.resolvedAt());
    }

    private String railRef(String id) {
        return engine().byIdempotencyKey(id + ":attempt_1").orElseThrow().railRef();
    }

    private RailEngine engine() {
        return embeddedRail.engine().orElseThrow();
    }

    private void faults(FaultInjection faults) {
        embeddedProcessor.engine().updateFaults(faults);
    }

    private List<String> eventsOf(String id) {
        return jdbc.queryForList("select type from outbox_events where aggregate_id = ? order by seq",
                String.class, id);
    }

    private int count(String sql, Object... arguments) {
        return jdbc.queryForObject(sql, Integer.class, arguments);
    }

    private String merchantId() {
        return merchant.merchantId().value();
    }

    private static String id(MvcResult result) throws Exception {
        return JsonPath.read(text(result), "$.id");
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static String key() {
        return "ik-" + UUID.randomUUID();
    }

    /** Runs the calls from one starting line and returns their results in order. */
    private static <T> List<T> together(List<Callable<T>> calls) throws Exception {
        CyclicBarrier start = new CyclicBarrier(calls.size());
        try (ExecutorService threads = Executors.newFixedThreadPool(calls.size())) {
            List<Future<T>> running = new ArrayList<>();
            for (Callable<T> call : calls) {
                running.add(threads.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> result : running) {
                results.add(result.get());
            }
            return results;
        }
    }
}
