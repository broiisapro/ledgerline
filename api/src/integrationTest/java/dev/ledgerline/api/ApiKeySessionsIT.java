package dev.ledgerline.api;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.support.AuthTestSupport;
import java.io.IOException;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.apache.catalina.Container;
import org.apache.catalina.Context;
import org.apache.catalina.Manager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * An API key is sent with every request, so a request that carries one needs no server-side
 * session: it creates none and is never answered with a cookie. Dashboard sessions are unaffected.
 *
 * <p>The requests go through the real servlet container and the sessions are counted by the
 * container's own session manager, because a mock request has neither a session store nor a
 * {@code Set-Cookie} header for the session cookie.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // these properties replace the list in PostgresIT, so every background worker is named again
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false",
        "ledgerline.payments.recovery.enabled=false",
        "ledgerline.recon.scheduler.enabled=false",
        "ledgerline.payouts.scheduler.enabled=false",
        "ledgerline.processor.events.enabled=false",
        "ledgerline.ledger.holds.expiry.enabled=false"
})
class ApiKeySessionsIT extends PostgresIT {

    private static final int REQUESTS = 1_000;

    @LocalServerPort
    private int port;

    @Autowired
    private ServletWebServerApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    // no cookie handler: a cookie is sent only where a test adds it
    private final HttpClient client = HttpClient.newHttpClient();

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @Test
    void aThousandApiKeyRequestsCreateNoSession() throws Exception {
        // the default limit would refuse some of them, depending on how fast this machine is
        jdbc.update("update api_keys set rate_limit_per_second = 10000 where merchant_id = ?",
                merchant.merchantId().value());

        long before = sessionsCreated();
        login(merchant);
        assertEquals(1, sessionsCreated() - before, "the counter must see the session a login creates");

        long createdBefore = sessionsCreated();
        int activeBefore = sessionManager().getActiveSessions();
        for (int i = 0; i < REQUESTS; i++) {
            HttpResponse<String> response = send(bearer("/v1/payment_intents?limit=1", merchant));
            assertEquals(200, response.statusCode(), response.body());
        }

        assertAll(
                () -> assertEquals(0, sessionsCreated() - createdBefore,
                        "sessions created by " + REQUESTS + " API-key requests"),
                () -> assertEquals(0, sessionManager().getActiveSessions() - activeBefore,
                        "sessions left open by " + REQUESTS + " API-key requests"));
    }

    @Test
    void anApiKeyResponseNeverSetsACookie() throws Exception {
        assertStateless(200, bearer("/v1/payment_intents", merchant));
        assertStateless(201, bearer("/v1/payment_intents", merchant)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "ik_" + UUID.randomUUID())
                .POST(HttpRequest.BodyPublishers.ofString("{\"amount_minor\":100,\"currency\":\"CAD\"}")));
    }

    @Test
    void anErrorResponseToAnApiKeyNeverSetsACookie() throws Exception {
        // answered by a controller, by authorization, by the key filter, and by the entry point
        assertStateless(400, bearer("/v1/payment_intents?status=nonsense", merchant));
        assertStateless(404, bearer("/v1/payment_intents/pi_missing", merchant));
        assertStateless(401, bearer("/v1/api_keys", merchant));
        assertStateless(400, bearer("/v1/payment_intents", merchant).header("Ledgerline-Version", "1999-01-01"));
        assertStateless(401, request("/v1/payment_intents").header("Authorization", "Bearer sk_test_unknown"));
    }

    @Test
    void aRevokedKeyLeavesNoWayBackIn() throws Exception {
        // a client that keeps cookies, as a browser or a script with a cookie jar does
        HttpClient keepsCookies = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        HttpResponse<String> withKey = keepsCookies.send(bearer("/v1/payment_intents", merchant).build(),
                HttpResponse.BodyHandlers.ofString(UTF_8));
        assertEquals(200, withKey.statusCode(), withKey.body());

        jdbc.update("update api_keys set revoked_at = now() where merchant_id = ?", merchant.merchantId().value());

        HttpResponse<String> afterRevocation = keepsCookies.send(request("/v1/payment_intents").build(),
                HttpResponse.BodyHandlers.ofString(UTF_8));
        assertEquals(401, afterRevocation.statusCode(), "nothing from the key's use may still authenticate");
    }

    @Test
    void anApiKeyWinsOverASessionCookieAndLeavesTheSessionAlone() throws Exception {
        AuthTestSupport.NewMerchant keyOwner = AuthTestSupport.from(context).newMerchant();
        String intent = createIntent(keyOwner);
        String cookie = login(merchant);
        String path = "/v1/payment_intents/" + intent;

        assertEquals(404, send(request(path).header("Cookie", cookie)).statusCode(),
                "the session's merchant does not own the intent");
        assertStateless(200, bearer(path, keyOwner).header("Cookie", cookie));
        assertStateless(401, bearer("/auth/me", keyOwner).header("Cookie", cookie));

        HttpResponse<String> me = send(request("/auth/me").header("Cookie", cookie));
        assertEquals(200, me.statusCode(), "the session must still be signed in: " + me.body());
        assertEquals(merchant.email(), JsonPath.read(me.body(), "$.user.email"));
    }

    @Test
    void anUnknownApiKeyFallsBackToTheSessionCookie() throws Exception {
        String cookie = login(merchant);

        assertStateless(200, request("/v1/payment_intents")
                .header("Authorization", "Bearer sk_test_unknown")
                .header("Cookie", cookie));
        assertEquals(200, send(request("/auth/me").header("Cookie", cookie)).statusCode());
    }

    /** The response has the expected status, sets no cookie, and no session was created for it. */
    private void assertStateless(int status, HttpRequest.Builder request) throws Exception {
        long before = sessionsCreated();
        HttpResponse<String> response = send(request);
        String label = response.request().method() + " " + response.uri().getPath() + " -> " + response.statusCode();
        assertAll(
                () -> assertEquals(status, response.statusCode(), label + ": " + response.body()),
                () -> assertEquals(List.of(), response.headers().allValues("Set-Cookie"), label + " Set-Cookie"),
                () -> assertEquals(0, sessionsCreated() - before, label + " sessions created"));
    }

    private String createIntent(AuthTestSupport.NewMerchant owner) throws Exception {
        HttpResponse<String> created = send(bearer("/v1/payment_intents", owner)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "ik_" + UUID.randomUUID())
                .POST(HttpRequest.BodyPublishers.ofString("{\"amount_minor\":100,\"currency\":\"CAD\"}")));
        assertEquals(201, created.statusCode(), created.body());
        return JsonPath.read(created.body(), "$.id");
    }

    /** Signs in and returns the session cookie as a {@code Cookie} header value. */
    private String login(AuthTestSupport.NewMerchant owner) throws Exception {
        HttpResponse<String> login = send(request("/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"" + owner.email() + "\",\"password\":\""
                        + owner.password() + "\"}")));
        assertEquals(200, login.statusCode(), login.body());
        return login.headers().allValues("Set-Cookie").stream()
                .flatMap(header -> HttpCookie.parse(header).stream())
                .filter(cookie -> cookie.getName().equals("ll_session"))
                .map(cookie -> cookie.getName() + "=" + cookie.getValue())
                .findFirst()
                .orElseThrow(() -> new AssertionError("login must set ll_session"));
    }

    private HttpRequest.Builder bearer(String path, AuthTestSupport.NewMerchant owner) {
        return request(path).header("Authorization", owner.authorization());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    /** Every session the container has created since it started, including the ones that have ended. */
    private long sessionsCreated() {
        return sessionManager().getSessionCounter();
    }

    private Manager sessionManager() {
        TomcatWebServer server = (TomcatWebServer) context.getWebServer();
        Container[] applications = server.getTomcat().getHost().findChildren();
        assertTrue(applications.length == 1, "expected one web application, found " + applications.length);
        return ((Context) applications[0]).getManager();
    }
}
