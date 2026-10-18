package dev.ledgerline.api.support;

import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.IssuedApiKey;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.ApplicationContext;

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
 * <p>{@code login(mockMvc, merchant)} (cookie + CSRF token) arrives with issue #20.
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
        String email = "merchant-" + UUID.randomUUID() + "@ledgerline.test";

        MerchantId merchantId = provisioner.create(name, email, PASSWORD, Arrays.asList(currencies));
        IssuedApiKey key = apiKeys.issue(merchantId);

        return new NewMerchant(merchantId, email, PASSWORD, "Bearer " + key.secret());
    }

    /**
     * One provisioned merchant. {@code authorization()} is the value for the
     * {@code Authorization} header; {@code email}/{@code password} are what issue #20's
     * {@code login(mockMvc, merchant)} signs in with.
     */
    public record NewMerchant(MerchantId merchantId, String email, String password, String authorization) {
    }
}
