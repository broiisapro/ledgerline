package dev.ledgerline.api.support;

import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.IssuedApiKey;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import jakarta.servlet.http.Cookie;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Provisions merchants and API keys for integration tests, so a test can talk to {@code /v1}
 * without going through the dashboard (FR-1.22).
 *
 * <p>{@link #newMerchant()} creates a merchant with its owner user and a freshly minted key, and
 * returns the merchant id plus the ready-made {@code Authorization} header value. Every call
 * creates a different merchant (unique email), so tests that check tenant scoping can use two.
 * Works on any test that has the application context, which every {@code PostgresIT} subclass has.
 *
 * <p>Usage:
 *
 * <pre>{@code
 * class PaymentIntentIT extends PostgresIT {
 *
 *     @Autowired
 *     private MockMvc mockMvc;
 *
 *     @Autowired
 *     private ApplicationContext context;
 *
 *     @Test
 *     void listsPaymentIntents() throws Exception {
 *         AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
 *
 *         mockMvc.perform(get("/v1/payment_intents")
 *                         .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
 *                 .andExpect(status().isOk())
 *                 .andExpect(ContractValidation.valid());
 *     }
 * }
 * }</pre>
 *
 * <p>{@link #login(MockMvc, NewMerchant)} returns the session cookie and CSRF token for dashboard
 * endpoints; {@code newMerchant()} also gives the email and password it uses.
 */
public final class AuthTestSupport {

    private static final String PASSWORD = "test-password";

    private final MerchantProvisioner provisioner;
    private final ApiKeyService apiKeys;
    private final AtomicInteger sequence = new AtomicInteger();

    public AuthTestSupport(MerchantProvisioner provisioner, ApiKeyService apiKeys) {
        this.provisioner = provisioner;
        this.apiKeys = apiKeys;
    }

    /** The support object for a test's application context; cheap, so build one per test. */
    public static AuthTestSupport from(ApplicationContext context) {
        return new AuthTestSupport(context.getBean(MerchantProvisioner.class), context.getBean(ApiKeyService.class));
    }

    /** A new merchant with CAD and USD enabled, its user, and an active API key. */
    public NewMerchant newMerchant() {
        return newMerchant(CurrencyCode.CAD, CurrencyCode.USD);
    }

    /** A new merchant with exactly the given currencies enabled. */
    public NewMerchant newMerchant(CurrencyCode... currencies) {
        int number = sequence.incrementAndGet();
        String name = "Test Merchant " + number;
        // the Atlassian validator applies Apache Commons' email check, which rejects the reserved
        // .test TLD the spec examples use; .dev keeps the synthetic address valid for contract tests
        String email = "merchant-" + UUID.randomUUID() + "@ledgerline.dev";

        MerchantId merchantId = provisioner.create(name, email, PASSWORD, Arrays.asList(currencies));
        IssuedApiKey key = apiKeys.issue(merchantId, "test key");

        return new NewMerchant(merchantId, email, PASSWORD, "Bearer " + key.secret());
    }

    /**
     * Signs the merchant's owner in through {@code POST /auth/login} and returns the servlet
     * session plus the CSRF token cookie, ready for {@link #withSession}.
     *
     * <p>MockMvc does not write {@code Set-Cookie} headers for servlet sessions, so the returned
     * {@link MockHttpSession} is the {@code ll_session} cookie's server-side half; real clients get
     * the cookie from the same response.
     */
    public LoggedIn login(MockMvc mockMvc, NewMerchant merchant) throws Exception {
        MvcResult result = mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + merchant.email() + "\",\"password\":\""
                                + merchant.password() + "\"}"))
                .andExpect(status().isOk())
                .andReturn();

        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        // the CSRF token materializes on the first request that reads it, which is GET /auth/me
        MvcResult me = mockMvc.perform(get("/auth/me").session(session))
                .andExpect(status().isOk())
                .andReturn();
        String csrfToken = me.getResponse().getHeader("X-CSRF-Token");
        return new LoggedIn(session, csrfToken);
    }

    /**
     * Attaches a session to a request the way a browser would: the servlet session, the
     * {@code ll_session} and {@code ll_csrf} cookies (which MockMvc otherwise never sends), and the
     * {@code X-CSRF-Token} header. Safe on reads, required on mutations.
     */
    public static MockHttpServletRequestBuilder withSession(MockHttpServletRequestBuilder builder, LoggedIn session) {
        return builder.session(session.session())
                .cookie(session.sessionCookie())
                .cookie(session.csrfCookie())
                .header("X-CSRF-Token", session.csrfToken());
    }

    /**
     * One provisioned merchant. {@code authorization()} is the value for the
     * {@code Authorization} header; {@code email}/{@code password} are what {@link #login} uses.
     */
    public record NewMerchant(MerchantId merchantId, String email, String password, String authorization) {
    }

    /**
     * A dashboard session: the servlet session behind {@code ll_session} and the {@code ll_csrf}
     * token. {@link #sessionCookie()} and {@link #csrfCookie()} exist because MockMvc never writes
     * cookies from servlet sessions or CSRF tokens; a real browser sends both automatically.
     */
    public record LoggedIn(MockHttpSession session, String csrfToken) {

        public Cookie sessionCookie() {
            return new Cookie("ll_session", session.getId());
        }

        public Cookie csrfCookie() {
            return new Cookie("ll_csrf", csrfToken);
        }
    }
}
