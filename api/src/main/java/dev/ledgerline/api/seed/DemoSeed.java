package dev.ledgerline.api.seed;

import static dev.ledgerline.db.jooq.Tables.API_KEYS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.USERS;

import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.IssuedApiKey;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * The demo seed of FR-1.31. It provisions the demo merchant through {@link
 * MerchantProvisioner} (so the chart of accounts exists) and then drives only the public HTTP API:
 * the demo clock through {@code /sim-control/*}, payments, refunds, disputes, payouts, webhooks and
 * reconciliation. No ledger table is written directly, which is the point of the exercise — the
 * demo data proves the product's own surfaces.
 *
 * <p>The run is deterministic from one seed. The payment plan ({@link SeedPlan}) fixes every
 * amount, currency, decline, timeout, refund and the two disputes; the simulated clock always
 * starts at the next UTC midnight plus 06:00 and advances one day per simulated business day; and
 * the processor seed is pinned so one dispute wins and the other loses. A second run detects the
 * demo merchant and does nothing, which is what makes {@code docker compose up} idempotent.
 *
 * <p>Every day ends with reconciliation, and every day's payout leaves the opening capital in
 * place: the payout amount is {@code available - openingReserve}, so the merchant has a working
 * balance and the payouts reflect the day's settled activity. Day {@value SeedPlan#SPECIAL_DAY} has
 * exactly one payment and is reconciled with the phantom corruption on, one skew and duplicate rate
 * one, producing exactly one {@code MISSING_IN_LEDGER}, one {@code DUPLICATE} and one {@code
 * AMOUNT_MISMATCH}.
 */
final class DemoSeed {

    private static final Logger LOG = LoggerFactory.getLogger(DemoSeed.class);
    private static final CurrencyCode[] DEMO_CURRENCIES = {
            CurrencyCode.CAD, CurrencyCode.USD, CurrencyCode.EUR
    };
    private static final List<String> WEBHOOK_EVENTS = List.of(
            "payment_intent.succeeded", "payment_intent.failed", "refund.succeeded",
            "dispute.opened", "dispute.won", "dispute.lost",
            "payout.paid", "payout.failed", "reconciliation.completed");
    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(90);
    /**
     * Far more than one machine sends. The seed, the load test, the smoke check and the contract
     * fuzzer are meant to reach the API, not the limit that protects it.
     */
    static final int REQUESTS_PER_SECOND = 10_000;

    private final SeedProperties properties;
    private final SeedApi api;
    private final DSLContext dsl;
    private final MerchantProvisioner provisioner;
    private final ApiKeyService apiKeys;

    private Instant now;
    private SeedApi.Session session;
    private long processorSeed;

    DemoSeed(SeedProperties properties, SeedApi api, DSLContext dsl, MerchantProvisioner provisioner,
             ApiKeyService apiKeys) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.api = Objects.requireNonNull(api, "api");
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.provisioner = Objects.requireNonNull(provisioner, "provisioner");
        this.apiKeys = Objects.requireNonNull(apiKeys, "apiKeys");
        this.processorSeed = properties.seed();
    }

    /**
     * A completed seed is a demo merchant plus the {@code days} reconciliation runs the seed ends
     * with. A merchant without them is a run that failed partway; the journal is append-only, so
     * the honest answer is to ask for {@code docker compose down -v} rather than silently no-op.
     */
    boolean alreadySeeded() {
        Record user = dsl.select(USERS.MERCHANT_ID).from(USERS)
                .where(USERS.EMAIL.eq(properties.email()))
                .fetchOne();
        if (user == null) {
            return false;
        }
        String merchantId = user.get(USERS.MERCHANT_ID);
        int payments = dsl.fetchCount(PAYMENT_INTENTS.where(PAYMENT_INTENTS.MERCHANT_ID.eq(merchantId)));
        int runs = dsl.fetchCount(DSL.table("recon_runs"));
        if (payments < properties.paymentIntents() || runs < properties.days()) {
            throw new SeedException("the demo merchant exists but only " + payments + " of "
                    + properties.paymentIntents() + " payments and " + runs + " of "
                    + properties.days() + " reconciliation runs completed; the seed failed partway. "
                    + "Run `docker compose down -v` and seed again.");
        }
        return true;
    }

    /**
     * The marker the compose healthcheck watches: the one-shot seed is "healthy" only once this
     * file exists, which is what makes {@code docker compose up --wait} wait for the seed to finish
     * instead of returning as soon as its process starts. It lives next to the load-test files on
     * the bind mount.
     */
    Path doneMarker() {
        Path accounts = Path.of(properties.accountsPath()).toAbsolutePath();
        Path directory = accounts.getParent();
        return (directory == null ? Path.of(".") : directory).resolve("seed.done");
    }

    void clearDoneMarker() {
        deleteMarker(doneMarker());
    }

    static void deleteMarker(Path marker) {
        try {
            Files.deleteIfExists(marker);
        } catch (IOException failure) {
            throw new SeedException("cannot clear the seed marker " + marker, failure);
        }
    }

    /**
     * Writes the marker with this run's identity: the epoch seconds at which the container's first
     * process started (issue #184). The compose healthcheck compares the content with {@code
     * /proc/1}'s creation time, so a {@code seed.done} left by an earlier run on the bind-mounted
     * {@code loadtest/build/seed} directory can never make a new {@code docker compose up --wait}
     * report the seed healthy before this run has finished.
     */
    void markDone() {
        writeMarker(doneMarker(), runId(Path.of("/proc/1")));
    }

    static void writeMarker(Path marker, String runId) {
        try {
            if (marker.getParent() != null) {
                Files.createDirectories(marker.getParent());
            }
            Files.writeString(marker, runId + "\n", StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new SeedException("cannot write the seed marker " + marker, failure);
        }
    }

    /** The whole-second creation time of the given process file, as {@code stat -c %Y} reports it. */
    static String runId(Path containerProcess) {
        try {
            return Long.toString(Files.getLastModifiedTime(containerProcess).toMillis() / 1000);
        } catch (IOException failure) {
            throw new SeedException("cannot read the seed container's start time from "
                    + containerProcess, failure);
        }
    }

    /** The full demo: merchant, webhook endpoint, capital, load accounts and thirty days of data. */
    void seed() {
        clearDoneMarker();
        api.waitForApi();
        String authorization = provisionDemoMerchant();
        this.session = api.login(properties.email(), properties.password());
        now = advanceSeconds(1);
        LOG.info("demo seed starts at simulated {} with {} payments over {} days (seed {})",
                now, properties.paymentIntents(), properties.days(), properties.seed());

        String webhookSecret = createWebhookEndpoint(authorization);
        registerSinkSecret(webhookSecret);
        fundOpeningCapital(authorization);
        // The 1,000 transfer accounts belong to their own merchant so the demo merchant's ledger
        // explorer stays a readable chart of accounts and the load test has its own bearer key.
        String loadAuthorization = provisionLoadMerchant();
        List<String> loadAccounts = createLoadAccounts(loadAuthorization);
        writeLoadAccountFiles(loadAccounts, loadAuthorization);

        List<SeedPlan.PlannedPayment> plan = SeedPlan.build(properties.seed(),
                properties.paymentIntents(), properties.days());
        List<CurrencyCode> currencies = List.of(DEMO_CURRENCIES);

        Instant dayStart = nextDayAtSix(now);
        now = advanceTo(dayStart);
        for (int day = 1; day <= properties.days(); day++) {
            final int currentDay = day;
            boolean special = day == SeedPlan.SPECIAL_DAY;
            if (special) {
                setFaults(specialFaults(processorSeed));
            }
            List<SeedPlan.PlannedPayment> todays = plan.stream()
                    .filter(payment -> payment.day() == currentDay).toList();
            int processed = 0;
            for (SeedPlan.PlannedPayment payment : todays) {
                if (payment.kind() == SeedPlan.Kind.DISPUTE) {
                    continue;
                }
                process(payment, authorization);
                processed++;
                if (processed % 25 == 0) {
                    now = advanceSeconds(60);
                }
            }
            if (day == SeedPlan.disputeDay(properties.days())) {
                seedDisputes(todays, authorization);
            }
            LocalDate businessDate = LocalDate.ofInstant(dayStart, ZoneOffset.UTC);
            now = advanceTo(dayStart.plus(Duration.ofDays(1)));
            reconcile(businessDate, authorization, special);
            if (special) {
                setFaults(cleanFaults(processorSeed));
            }
            payout(authorization);
            dayStart = now;
            LOG.info("demo day {} ({}) done at simulated {}", day, businessDate, now);
        }

        awaitFirstWebhookDelivery();
        assertBooksBalanced(authorization);
        System.out.println("SEED DEMO API KEY: " + authorization.substring("Bearer ".length()));
        System.out.println("SEED OK: " + properties.paymentIntents() + " payment intents over "
                + properties.days() + " days, " + loadAccounts.size() + " load accounts, "
                + properties.days() + " reconciliation runs");
        LOG.info("demo seed complete; currencies {}", currencies);
        markDone();
    }

    /** The merchant and one-time key a provision run returns (used by the smoke check). */
    record Provisioned(String merchantId, String email, String authorization) {
    }

    /** Creates a throwaway merchant and key for the smoke check; no demo data and no clock move. */
    Provisioned provision() {
        MerchantId merchantId = provisioner.create(properties.name(), properties.email(),
                properties.password(), List.of(DEMO_CURRENCIES));
        IssuedApiKey key = issueKey(merchantId, "smoke key");
        LOG.info("provisioned merchant {} with API key {}", merchantId.value(), key.displayPrefix());
        return new Provisioned(merchantId.value(), properties.email(), "Bearer " + key.secret());
    }

    /** Creates the demo merchant and key for the full seed. */
    String provisionDemoMerchant() {
        Provisioned provisioned = provision();
        return provisioned.authorization();
    }

    /** The load test's own merchant, its chart of accounts and one bearer key. */
    String provisionLoadMerchant() {
        MerchantId merchantId = provisioner.create("Ledgerline Load Test", "loadtest@ledgerline.test",
                properties.password(), List.of(DEMO_CURRENCIES));
        IssuedApiKey key = issueKey(merchantId, "load test key");
        LOG.info("provisioned the load-test merchant {} with API key {}", merchantId.value(),
                key.displayPrefix());
        return "Bearer " + key.secret();
    }

    private IssuedApiKey issueKey(MerchantId merchantId, String name) {
        IssuedApiKey key = apiKeys.issue(merchantId, name);
        dsl.update(API_KEYS)
                .set(API_KEYS.RATE_LIMIT_PER_SECOND, REQUESTS_PER_SECOND)
                .where(API_KEYS.ID.eq(key.id()))
                .execute();
        return key;
    }

    private void seedDisputes(List<SeedPlan.PlannedPayment> todays, String authorization) {
        List<SeedPlan.PlannedPayment> disputes = todays.stream()
                .filter(payment -> payment.kind() == SeedPlan.Kind.DISPUTE).toList();
        if (disputes.isEmpty()) {
            return;
        }
        List<String> ids = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (SeedPlan.PlannedPayment dispute : disputes) {
            JsonNode intent = createIntent(dispute, authorization);
            ids.add(intent.get("id").asString());
            keys.add(intent.get("id").asString() + ":attempt_1");
        }
        long processorSeed = DisputeSeed.find(keys.get(0), keys.get(1));
        this.processorSeed = processorSeed;
        setFaults(cleanFaults(processorSeed));
        confirm(ids.get(0), disputes.get(0), authorization);
        confirm(ids.get(1), disputes.get(1), authorization);
        // the dispute opens 2s after the charge and resolves 10s after it opens
        now = advanceSeconds(60);
        awaitIntent(ids.get(0), "succeeded", authorization);
        awaitIntent(ids.get(1), "dispute_lost", authorization);
        LOG.info("two disputes resolved: {} won, {} lost (processor seed {})", ids.get(0), ids.get(1),
                processorSeed);
    }

    private void process(SeedPlan.PlannedPayment payment, String authorization) {
        JsonNode intent = createIntent(payment, authorization);
        String id = intent.get("id").asString();
        JsonNode confirmed = confirm(id, payment, authorization);
        String state = confirmed.get("state").asString();
        if ("processing".equals(state)) {
            // a timeout-injected charge is approved on the rail; the recovery worker resolves it
            state = awaitIntent(id, null, authorization);
        }
        if (payment.refund() && "succeeded".equals(state)) {
            refund(id, payment, authorization);
        }
    }

    private JsonNode createIntent(SeedPlan.PlannedPayment payment, String authorization) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount_minor", payment.amountMinor());
        body.put("currency", payment.currency().name());
        body.put("description", "Demo order " + payment.day() + "-" + payment.amountMinor());
        return api.post("/v1/payment_intents", body, authorization, SeedApi.idempotencyKey());
    }

    private JsonNode confirm(String intentId, SeedPlan.PlannedPayment payment, String authorization) {
        return api.post("/v1/payment_intents/" + intentId + "/confirm",
                Map.of("payment_method", payment.kind().paymentMethod()), authorization,
                SeedApi.idempotencyKey());
    }

    private void refund(String intentId, SeedPlan.PlannedPayment payment, String authorization) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("payment_intent", intentId);
        body.put("reason", "requested_by_customer");
        if (!payment.fullRefund()) {
            body.put("amount_minor", Math.max(1, payment.amountMinor() / 3));
        }
        api.post("/v1/refunds", body, authorization, SeedApi.idempotencyKey());
    }

    /** Polls an intent until it reaches {@code expected}, or leaves {@code processing} when null. */
    private String awaitIntent(String intentId, String expected, String authorization) {
        final String[] state = {null};
        SeedApi.await("payment intent " + intentId,
                POLL_TIMEOUT,
                () -> {
                    JsonNode intent = api.get("/v1/payment_intents/" + intentId, authorization);
                    state[0] = intent.get("state").asString();
                    return expected == null
                            ? !"processing".equals(state[0]) && !"requires_payment_method".equals(state[0])
                            : expected.equals(state[0]);
                });
        return state[0];
    }

    private void reconcile(LocalDate date, String authorization, boolean special) {
        JsonNode run = api.post("/v1/reconciliation/runs",
                Map.of("settlement_date", date.toString()), authorization, SeedApi.idempotencyKey());
        int breaks = run.get("breaks_count").asInt();
        if (special) {
            JsonNode counts = run.get("breaks_by_type");
            int missingInLedger = counts.path("missing_in_ledger").asInt();
            int duplicate = counts.path("duplicate").asInt();
            int mismatch = counts.path("amount_mismatch").asInt();
            if (breaks != 3 || missingInLedger != 1 || duplicate != 1 || mismatch != 1) {
                throw new SeedException("the corrupted reconciliation of " + date + " produced "
                        + breaks + " break(s) " + counts + ", expected one of each kind");
            }
        } else if (breaks != 0) {
            throw new SeedException("reconciliation of " + date + " produced " + breaks
                    + " unexpected break(s): " + run.get("breaks_by_type"));
        }
        LOG.info("reconciled {}: matched={} breaks={}", date, run.get("matched_count").asInt(), breaks);
    }

    /**
     * Pays out the day's settled proceeds while leaving the opening reserve untouched, then advances
     * an hour so the rail's {@code payout.paid} event is due and waits for the consumer to apply it.
     * A day whose refunds outweigh its settlements has nothing to pay and is skipped.
     */
    private void payout(String authorization) {
        JsonNode balances = api.get("/v1/balances", authorization);
        for (JsonNode balance : balances.get("data")) {
            String currency = balance.get("currency").asString();
            long available = balance.get("available_minor").asLong();
            long amount = available - properties.reserveMinor();
            if (amount <= 0) {
                continue;
            }
            JsonNode payout = api.post("/v1/payouts",
                    Map.of("currency", currency, "amount_minor", amount), authorization,
                    SeedApi.idempotencyKey());
            String id = payout.get("id").asString();
            // The rail resolves a payout two seconds after submission. Five seconds is enough for
            // the event feed and the consumer's next poll, and keeps the application time on the
            // same UTC business date as the record's occurred_at.
            now = advanceSeconds(5);
            SeedApi.await("payout " + id, POLL_TIMEOUT, () -> {
                String status = api.get("/v1/payouts/" + id, authorization).get("status").asString();
                if ("failed".equals(status)) {
                    throw new SeedException("demo payout " + id + " failed at the simulated rail");
                }
                return "paid".equals(status);
            });
        }
    }

    private String createWebhookEndpoint(String authorization) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", properties.webhookUrl());
        body.put("enabled_events", WEBHOOK_EVENTS);
        body.put("api_version", "2027-02-01");
        JsonNode endpoint = api.post("/v1/webhook_endpoints", body, authorization,
                SeedApi.idempotencyKey());
        String secret = endpoint.get("secret").asString();
        if (secret == null || secret.isBlank()) {
            throw new SeedException("POST /v1/webhook_endpoints returned no secret");
        }
        LOG.info("registered webhook endpoint {} for the compose sink", endpoint.get("id").asString());
        return secret;
    }

    /** Hands the one-time whsec_ value to the sink so it can verify deliveries. */
    private void registerSinkSecret(String secret) {
        api.putAbsolute(api.sinkUrl() + "/config/secret", Map.of("secret", secret));
    }

    /**
     * Gives the merchant a working balance in every demo currency through a legal, balanced entry:
     * Dr {@code demo_capital} (an ASSET) / Cr {@code merchant_balance} (a LIABILITY). The capital
     * account is created through the public API and has no processor reference, so reconciliation
     * never sees it. The daily payout leaves this reserve in place.
     */
    private void fundOpeningCapital(String authorization) {
        for (CurrencyCode currency : DEMO_CURRENCIES) {
            String capital = createAccount(authorization, "demo_capital", currency, 0);
            String balance = accountId(authorization, "merchant_balance", currency)
                    .orElseThrow(() -> new SeedException("the chart of accounts has no merchant_balance "
                            + currency));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("type", "OPENING");
            entry.put("description", "demo opening capital " + currency);
            entry.put("postings", List.of(
                    Map.of("account_id", capital, "amount_minor", properties.reserveMinor(),
                            "currency", currency.name(), "layer", "POSTED"),
                    Map.of("account_id", balance, "amount_minor", -properties.reserveMinor(),
                            "currency", currency.name(), "layer", "POSTED")));
            api.post("/v1/ledger/entries", entry, authorization, SeedApi.idempotencyKey());
        }
    }

    private List<String> createLoadAccounts(String authorization) {
        List<String> accounts = new ArrayList<>(properties.transferAccounts());
        for (int index = 0; index < properties.transferAccounts(); index++) {
            String name = "load_account_%04d".formatted(index + 1);
            String id = createAccount(authorization, name, CurrencyCode.CAD, 1_000_000_000L);
            accounts.add(id);
        }
        LOG.info("created {} load-test accounts", accounts.size());
        return accounts;
    }

    private String createAccount(String authorization, String name, CurrencyCode currency, long overdraft) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "ASSET");
        body.put("currency", currency.name());
        body.put("name", name);
        body.put("overdraft_limit_minor", overdraft);
        body.put("metadata", Map.of("purpose", "demo"));
        return api.post("/v1/ledger/accounts", body, authorization, SeedApi.idempotencyKey())
                .get("id").asString();
    }

    private Optional<String> accountId(String authorization, String name, CurrencyCode currency) {
        JsonNode page = api.get("/v1/ledger/accounts?currency=" + currency
                + "&type=LIABILITY&limit=100", authorization);
        for (JsonNode account : page.get("data")) {
            if (name.equals(account.get("name").asString())) {
                return Optional.of(account.get("id").asString());
            }
        }
        return Optional.empty();
    }

    private void writeLoadAccountFiles(List<String> accounts, String authorization) {
        try {
            Path accountsPath = Path.of(properties.accountsPath());
            if (accountsPath.getParent() != null) {
                Files.createDirectories(accountsPath.getParent());
            }
            Files.writeString(accountsPath, String.join(System.lineSeparator(), accounts)
                    + System.lineSeparator(), StandardCharsets.UTF_8);
            Path keyPath = Path.of(properties.apiKeyPath());
            if (keyPath.getParent() != null) {
                Files.createDirectories(keyPath.getParent());
            }
            Files.writeString(keyPath, authorization.substring("Bearer ".length())
                    + System.lineSeparator(), StandardCharsets.UTF_8);
            LOG.info("wrote {} and {}", accountsPath.toAbsolutePath(), keyPath.toAbsolutePath());
        } catch (IOException failure) {
            throw new SeedException("cannot write the load-test files", failure);
        }
    }

    private void awaitFirstWebhookDelivery() {
        final boolean[] delivered = {false};
        SeedApi.await("the first webhook delivery", Duration.ofSeconds(60), () -> {
            JsonNode received = api.getAbsolute(api.sinkUrl() + "/received");
            for (JsonNode delivery : received.get("deliveries")) {
                JsonNode event = delivery.get("event");
                if (event != null && event.path("type").asString().startsWith("payment_intent.")) {
                    delivered[0] = true;
                    return true;
                }
            }
            return false;
        });
        if (!delivered[0]) {
            throw new SeedException("the webhook sink received no payment_intent event");
        }
    }

    private void assertBooksBalanced(String authorization) {
        JsonNode integrity = api.get("/v1/ledger/integrity", authorization);
        if (!integrity.get("ok").asBoolean()) {
            throw new SeedException("the ledger integrity check failed: " + integrity);
        }
        JsonNode trial = api.get("/v1/ledger/trial_balance", authorization);
        if (!trial.get("balanced").asBoolean()) {
            throw new SeedException("the trial balance is not zero: " + trial.get("rows"));
        }
        for (JsonNode row : trial.get("rows")) {
            if (row.get("net_minor").asLong() != 0) {
                throw new SeedException("trial balance row is not zero: " + row);
            }
        }
        LOG.info("ledger integrity ok and trial balance zero per currency and layer");
    }

    private Instant advanceSeconds(long seconds) {
        JsonNode clock = api.postSession("/sim-control/clock/advance",
                Map.of("duration_seconds", seconds), session());
        now = Instant.parse(clock.get("now").asString());
        syncSinkClock();
        return now;
    }

    /**
     * The demo's business time is ahead of wall time, so the sink's five-minute signature tolerance
     * needs to be told the same time after every advance. The sink is local test tooling; its
     * verifier, HMAC and tolerance stay the reference library's.
     */
    private void syncSinkClock() {
        api.putAbsolute(api.sinkUrl() + "/config/clock", Map.of("now", now.toString()));
    }

    private SeedApi.Session session() {
        if (session == null) {
            session = api.login(properties.email(), properties.password());
        }
        return session;
    }

    private Instant advanceTo(Instant target) {
        long seconds = Duration.between(now, target).getSeconds();
        if (seconds < 1) {
            throw new SeedException("cannot advance the simulated clock backwards from " + now
                    + " to " + target);
        }
        advanceSeconds(seconds);
        if (!now.equals(target)) {
            // the API answers in whole seconds; the target is already whole seconds, so a drift
            // means the two clocks disagree; keep the seed's exact schedule and let the next call
            // correct it from the API's answer
            now = target;
        }
        return now;
    }

    private static Instant nextDayAtSix(Instant from) {
        return from.atZone(ZoneOffset.UTC).toLocalDate().plusDays(1)
                .atTime(6, 0).toInstant(ZoneOffset.UTC);
    }

    private void setFaults(Map<String, Object> faults) {
        api.putSession("/sim-control/faults", faults, session());
    }

    private static Map<String, Object> cleanFaults(long seed) {
        return faults(seed, 0, 0.0, 0, 0.0);
    }

    private static Map<String, Object> specialFaults(long seed) {
        // one phantom, every real record duplicated once, one skewed record: one break of each kind
        return faults(seed, 1, 1.0, 250, 0.0);
    }

    private static Map<String, Object> faults(long seed, int phantomCount, double duplicateRate,
            long skewMinor, double dropRate) {
        Map<String, Object> faults = new LinkedHashMap<>();
        faults.put("decline_rate", 0.0);
        faults.put("timeout_rate", 0.0);
        faults.put("error_rate", 0.0);
        faults.put("latency_p50_ms", 0);
        faults.put("latency_p99_ms", 0);
        faults.put("settlement_drop_rate", dropRate);
        faults.put("settlement_duplicate_rate", duplicateRate);
        faults.put("settlement_amount_skew_minor", skewMinor);
        faults.put("settlement_phantom_count", phantomCount);
        faults.put("payout_failure_rate", 0.0);
        faults.put("seed", seed);
        return faults;
    }
}
