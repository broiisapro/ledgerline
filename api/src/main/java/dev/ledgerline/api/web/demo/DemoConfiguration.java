package dev.ledgerline.api.web.demo;

import dev.ledgerline.api.auth.Authorities;
import dev.ledgerline.api.auth.AccountDirectory;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.PaymentConfirmations;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.web.RequestIdFilter;
import dev.ledgerline.api.webhooks.WebhookEndpointService;
import dev.ledgerline.api.webhooks.WebhookSecretCipher;
import dev.ledgerline.api.webhooks.WebhookSigner;
import java.time.Clock;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import tools.jackson.databind.ObjectMapper;

/**
 * Demo hygiene beans (PRD section 14, issues #133/#158), all behind
 * {@code ledgerline.sim.enabled} ({@code LEDGERLINE_DEMO_MODE}), so none of them exists in a
 * normal deployment: the per-IP rate limiter, the demo epoch service and reset, the embedded
 * webhook sink used by the single-service hosted demo, its signature verifier, and the registrar
 * that gives every epoch an endpoint pointing back at it.
 *
 * <p>The sink has its own security chain because it must accept unauthenticated webhook POSTs
 * while its read side stays session-only. It is ordered before the simulator chain and the API
 * chain, exactly like {@code /sim-control/*} is.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(DemoProperties.class)
public class DemoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(DemoConfiguration.class);

    /** The in-memory per-IP limiter; see {@link DemoRateLimitFilter} for its assumptions. */
    @Bean
    FilterRegistrationBean<DemoRateLimitFilter> demoRateLimitRegistration(DemoProperties properties, Clock clock,
            IdGenerator ids, ObjectMapper json) {
        FilterRegistrationBean<DemoRateLimitFilter> registration =
                new FilterRegistrationBean<>(new DemoRateLimitFilter(properties, clock, ids, json));
        registration.setName("demoRateLimitFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        registration.addUrlPatterns("/*");
        return registration;
    }

    @Bean
    DemoEpochService demoEpochService(DSLContext dsl, MerchantProvisioner provisioner, AccountDirectory directory,
            PaymentIntents intents, PaymentConfirmations confirmations, MerchantLedgers ledgers,
            TransactionHelper transactions, DemoProperties properties, DemoWebhookRegistrar webhooks) {
        return new DemoEpochService(dsl, provisioner, directory, intents, confirmations, ledgers, transactions,
                properties, webhooks);
    }

    /**
     * The public origin a demo epoch registers its embedded sink on (issue #158). The hosted demo
     * sets {@code LEDGERLINE_PUBLIC_BASE_URL}; a local stack or a test lets the API derive the
     * origin from the server it is running, so the self-call never leaves the process.
     */
    @Bean
    DemoPublicBaseUrl demoPublicBaseUrl(@Value("${ledgerline.public-base-url:}") String configured,
            ApplicationContext context) {
        return new DemoPublicBaseUrl(configured, context);
    }

    @Bean
    DemoWebhookRegistrar demoWebhookRegistrar(WebhookEndpointService endpoints, DemoPublicBaseUrl baseUrl) {
        return new DemoWebhookRegistrar(endpoints, baseUrl);
    }

    /** Verifies received deliveries against the sending endpoint's single stored secret. */
    @Bean
    DemoWebhookVerifier demoWebhookVerifier(DSLContext dsl, WebhookSecretCipher cipher, WebhookSigner signer) {
        return new DemoWebhookVerifier(dsl, cipher, signer);
    }

    /**
     * Optional first-epoch seed for the hosted demo, which has no seed container. Compose leaves
     * it off so the full seed owns the first epoch. A failure is logged and the app still starts:
     * the operator can press Reset, and refusing to boot would only hide the dashboard.
     */
    @Bean
    @ConditionalOnProperty(prefix = "ledgerline.demo", name = "auto-seed", havingValue = "true")
    ApplicationRunner demoEpochInitializer(DemoEpochService epochs) {
        return args -> {
            try {
                epochs.ensureEpoch().ifPresent(epoch -> LOG.info(
                        "demo mode seeded the first epoch merchant_id={} email={}",
                        epoch.merchantId().value(), epoch.email()));
            } catch (RuntimeException failure) {
                LOG.error("demo mode could not seed the first epoch; POST /sim-control/demo/reset retries it",
                        failure);
            }
        };
    }

    @Bean
    DemoWebhookSink demoWebhookSink(Clock clock, DemoWebhookVerifier verifier) {
        return new DemoWebhookSink(clock, verifier);
    }

    @Bean
    @Order(0)
    SecurityFilterChain demoWebhookSinkSecurity(HttpSecurity http, RequestIdFilter requestIdFilter,
            SecurityContextRepository sessions) throws Exception {
        http
                .securityMatcher("/demo/webhook-sink/**")
                // a webhook sender has no dashboard cookie, so it cannot present a CSRF token
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .securityContext(context -> context.securityContextRepository(sessions))
                .requestCache(AbstractHttpConfigurer::disable)
                .addFilterBefore(requestIdFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.POST, "/demo/webhook-sink").permitAll()
                        .anyRequest().hasAuthority(Authorities.SESSION))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
        return http.build();
    }
}
