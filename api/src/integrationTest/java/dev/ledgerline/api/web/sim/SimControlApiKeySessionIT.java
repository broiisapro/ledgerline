package dev.ledgerline.api.web.sim;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;

/**
 * Reading the simulated clock with an API key leaves no session behind, and a signed-in dashboard
 * still reaches the controls. It uses a real port because a mock request never sets the session
 * cookie.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ledgerline.sim.enabled=true",
        // these replace the properties of PostgresIT, so the background workers are switched off again
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false",
        "ledgerline.payments.recovery.enabled=false",
        "ledgerline.recon.scheduler.enabled=false",
        "ledgerline.payouts.scheduler.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=2"
})
class SimControlApiKeySessionIT extends PostgresIT {

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    private final HttpClient client = HttpClient.newHttpClient();

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @Test
    void readingTheClockWithAnApiKeySetsNoSessionCookie() throws Exception {
        HttpResponse<String> clock = send(request("/sim-control/clock")
                .header("Authorization", merchant.authorization()));

        assertThat(clock.statusCode()).as(clock.body()).isEqualTo(200);
        assertThat(clock.headers().allValues("Set-Cookie")).noneMatch(cookie -> cookie.startsWith("ll_session="));
    }

    @Test
    void aDashboardSessionStillReachesTheControls() throws Exception {
        HttpResponse<String> login = send(request("/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"" + merchant.email()
                        + "\",\"password\":\"" + merchant.password() + "\"}")));
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        String session = login.headers().allValues("Set-Cookie").stream()
                .flatMap(header -> HttpCookie.parse(header).stream())
                .filter(cookie -> cookie.getName().equals("ll_session"))
                .map(cookie -> cookie.getName() + "=" + cookie.getValue())
                .findFirst().orElseThrow();

        assertThat(send(request("/sim-control/faults").header("Cookie", session)).statusCode()).isEqualTo(200);
        assertThat(send(request("/sim-control/faults")).statusCode()).as("signed out").isEqualTo(401);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
