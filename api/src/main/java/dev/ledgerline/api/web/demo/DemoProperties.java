package dev.ledgerline.api.web.demo;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Demo hygiene settings (PRD section 14, issue #133), bound from {@code LEDGERLINE_DEMO_*}.
 *
 * <p>They only exist while demo mode is on ({@code LEDGERLINE_DEMO_MODE}, bound to
 * {@code ledgerline.sim.enabled}); a normal deployment has no rate limit, no demo epoch and no
 * embedded sink because none of the beans behind them are created.
 *
 * <p>{@code rateLimitPerMinute} is the per-IP budget for mutating requests under {@code /v1/**}
 * and {@code /sim-control/**}. {@code exemptLoopback} keeps the one-command compose demo and its
 * scripts (smoke, Playwright) from rate-limiting themselves; the hosted demo receives real client
 * addresses, so it is limited. {@code trustForwardedFor} makes the limiter read the first
 * {@code X-Forwarded-For} hop instead of the proxy socket address; Render's edge sets that header,
 * and it must stay off for direct deployments where a client could spoof it.
 *
 * <p>{@code password} is the demo merchant's login password. The default is the documented local
 * value; any hosted run sets {@code LEDGERLINE_DEMO_PASSWORD}. It is never logged.
 */
@ConfigurationProperties(prefix = "ledgerline.demo")
public record DemoProperties(Boolean autoSeed, String email, String password, Boolean trustForwardedFor,
        Boolean exemptLoopback, Integer rateLimitPerMinute) {

    public static final String DEFAULT_EMAIL = "demo@ledgerline.test";
    public static final String DEFAULT_PASSWORD = "demo-password";
    public static final int DEFAULT_RATE_LIMIT_PER_MINUTE = 10;

    public DemoProperties {
        autoSeed = autoSeed != null && autoSeed;
        trustForwardedFor = trustForwardedFor != null && trustForwardedFor;
        exemptLoopback = exemptLoopback == null || exemptLoopback;
        rateLimitPerMinute = rateLimitPerMinute == null || rateLimitPerMinute < 1
                ? DEFAULT_RATE_LIMIT_PER_MINUTE
                : rateLimitPerMinute;
        email = email == null || email.isBlank() ? DEFAULT_EMAIL : email;
        password = password == null || password.isBlank() ? DEFAULT_PASSWORD : password;
    }
}
