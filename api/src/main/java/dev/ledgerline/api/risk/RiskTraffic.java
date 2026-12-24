package dev.ledgerline.api.risk;

import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.fraud.FraudTraffic;
import dev.ledgerline.sim.fraud.SimulatedPayment;
import java.net.HttpCookie;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * Sends labelled traffic to a running API, for one new merchant, and stores what every payment
 * really was. The payments, refunds and the simulated clock all go through the public API, so the
 * risk check sees them like anybody else's; only the merchant and the labels are written directly,
 * because the API offers neither.
 *
 * <p>The API has to run in demo mode: the traffic covers days, and only there the clock can be moved.
 */
class RiskTraffic {

    private static final String API_VERSION = "2027-02-01";
    /** Refunds are paid out of settled money, and none of the traffic settles while it is sent. */
    private static final long OPENING_BALANCE_MINOR = 100_000_000;

    private final RestClient http;
    private final MerchantProvisioner provisioner;
    private final ApiKeyService apiKeys;
    private final RiskLabelStore labels;

    RiskTraffic(String apiUrl, MerchantProvisioner provisioner, ApiKeyService apiKeys, RiskLabelStore labels) {
        this.http = RestClient.builder().baseUrl(apiUrl).defaultHeader("Ledgerline-Version", API_VERSION).build();
        this.provisioner = Objects.requireNonNull(provisioner, "provisioner");
        this.apiKeys = Objects.requireNonNull(apiKeys, "apiKeys");
        this.labels = Objects.requireNonNull(labels, "labels");
    }

    /**
     * What a run left behind.
     *
     * @param from      just before the first payment, on the API's clock
     * @param to        just after the last one
     * @param labels    payments by what they really were
     * @param decisions payments by what the risk check did with them
     */
    record Result(String merchantId, String email, String apiKey, Instant from, Instant to,
                  Map<String, Integer> labels, Map<String, Integer> decisions) {
    }

    Result run(long seed, int rounds) {
        List<SimulatedPayment> traffic = FraudTraffic.generate(seed, rounds);
        String email = "risk-traffic+" + UUID.randomUUID() + "@ledgerline.test";
        String password = UUID.randomUUID().toString();
        MerchantId merchant = provisioner.create("Risk Traffic", email, password, List.of(CurrencyCode.CAD));
        String apiKey = apiKeys.issue(merchant, "risk traffic").secret();
        Session session = login(email, password);
        fund(apiKey);

        Map<String, Integer> byLabel = new TreeMap<>();
        Map<String, Integer> byAction = new TreeMap<>();
        Instant from = advance(session, 1);
        for (SimulatedPayment payment : traffic) {
            if (payment.after().isPositive()) {
                advance(session, payment.after().toSeconds());
            }
            byAction.merge(pay(apiKey, payment), 1, Integer::sum);
            byLabel.merge(payment.label().wireName(), 1, Integer::sum);
        }
        return new Result(merchant.value(), email, apiKey, from, advance(session, 1), byLabel, byAction);
    }

    /** Makes one payment and returns what the risk check did with it. */
    private String pay(String apiKey, SimulatedPayment payment) {
        JsonNode created = post(apiKey, "/v1/payment_intents", Map.of(
                "amount_minor", payment.amountMinor(),
                "currency", payment.currency().name(),
                "metadata", Map.of("simulated_card_country", payment.cardCountry(),
                        "simulated_ip_country", payment.ipCountry())));
        String id = created.get("id").asString();
        labels.save(id, payment.label(), Instant.parse(created.get("created_at").asString()));

        JsonNode confirmed = post(apiKey, "/v1/payment_intents/" + id + "/confirm",
                Map.of("payment_method", payment.paymentMethod()));
        if (payment.refunded() && "succeeded".equals(confirmed.get("state").asString())) {
            post(apiKey, "/v1/refunds", Map.of("payment_intent", id, "reason", "requested_by_customer"));
        }
        if ("risk_blocked".equals(confirmed.path("failure_code").asString(""))) {
            return RiskAssessment.Action.BLOCK.name();
        }
        return confirmed.hasNonNull("review_status")
                ? RiskAssessment.Action.REVIEW.name()
                : RiskAssessment.Action.ALLOW.name();
    }

    private void fund(String apiKey) {
        String capital = post(apiKey, "/v1/ledger/accounts", Map.of("type", "ASSET", "currency", "CAD",
                "name", "opening_capital", "overdraft_limit_minor", 0)).get("id").asString();
        JsonNode accounts = http.get().uri("/v1/ledger/accounts?currency=CAD&type=LIABILITY&limit=100")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .retrieve().body(JsonNode.class);
        String balance = accounts.get("data").valueStream()
                .filter(account -> "merchant_balance".equals(account.get("name").asString()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("the new merchant has no merchant_balance account"))
                .get("id").asString();
        post(apiKey, "/v1/ledger/entries", Map.of("type", "OPENING", "description", "opening capital",
                "postings", List.of(posting(capital, OPENING_BALANCE_MINOR), posting(balance, -OPENING_BALANCE_MINOR))));
    }

    private static Map<String, Object> posting(String account, long amountMinor) {
        return Map.of("account_id", account, "amount_minor", amountMinor, "currency", "CAD", "layer", "POSTED");
    }

    private JsonNode post(String apiKey, String path, Map<String, Object> body) {
        return http.post().uri(path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .header("Idempotency-Key", "ik_" + UUID.randomUUID().toString().replace("-", ""))
                .body(body)
                .retrieve().body(JsonNode.class);
    }

    /** The clock is moved with a dashboard session; an API key may only read it. */
    private record Session(String cookies, String csrfToken) {
    }

    private Session login(String email, String password) {
        ResponseEntity<JsonNode> answer = http.post().uri("/auth/login")
                .body(Map.of("email", email, "password", password))
                .retrieve().toEntity(JsonNode.class);
        String cookies = answer.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).stream()
                .flatMap(header -> HttpCookie.parse(header).stream())
                .map(cookie -> cookie.getName() + "=" + cookie.getValue())
                .collect(Collectors.joining("; "));
        return new Session(cookies, answer.getBody().get("csrf_token").asString());
    }

    private Instant advance(Session session, long seconds) {
        try {
            JsonNode clock = http.post().uri("/sim-control/clock/advance")
                    .header(HttpHeaders.COOKIE, session.cookies())
                    .header("X-CSRF-Token", session.csrfToken())
                    .body(Map.of("duration_seconds", seconds))
                    .retrieve().body(JsonNode.class);
            return Instant.parse(clock.get("now").asString());
        } catch (HttpClientErrorException.NotFound notInDemoMode) {
            throw new IllegalStateException("the API has no simulated clock; start it with LEDGERLINE_DEMO_MODE=true",
                    notInDemoMode);
        }
    }
}
