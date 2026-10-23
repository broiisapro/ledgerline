package dev.ledgerline.api.web.demo;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Demo mode's per-IP budget for mutating requests (PRD section 14, issue #133): 10 requests per
 * minute under {@code /v1/**} and {@code /sim-control/**}, then {@code 429 rate_limited} with
 * {@code Retry-After} in problem+json. It is the guard that keeps a public free-tier demo from
 * being used to hammer the instance.
 *
 * <p>The counters are in memory and keyed by client IP. That is deliberately a single-instance
 * assumption: the hosted demo is one Render web service, and a restart only resets the window.
 * A multi-instance deployment would need a shared counter (Postgres or Redis).
 *
 * <p>Loopback addresses are exempt by default so {@code docker compose} demos, {@code smoke.sh}
 * and Playwright never rate-limit themselves; the tests prove enforcement with a non-loopback
 * remote address. {@code X-Forwarded-For} is only consulted when explicitly trusted, because a
 * direct deployment that echoed a client-supplied header would let a caller mint new budgets.
 */
final class DemoRateLimitFilter extends OncePerRequestFilter {

    private static final Set<String> MUTATING = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final long WINDOW_SECONDS = 60;
    private static final int PRUNE_AT = 10_000;

    private final DemoProperties properties;
    private final Clock clock;
    private final IdGenerator ids;
    private final ObjectMapper json;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    DemoRateLimitFilter(DemoProperties properties, Clock clock, IdGenerator ids, ObjectMapper json) {
        this.properties = properties;
        this.clock = clock;
        this.ids = ids;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!MUTATING.contains(request.getMethod().toUpperCase(Locale.ROOT))) {
            return true;
        }
        String path = request.getRequestURI();
        boolean guarded = path.equals("/v1") || path.startsWith("/v1/")
                || path.equals("/sim-control") || path.startsWith("/sim-control/");
        return !guarded || (properties.exemptLoopback() && isLoopback(request.getRemoteAddr()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String client = clientKey(request);
        long minute = clock.instant().getEpochSecond() / WINDOW_SECONDS;
        prune(minute);

        Window updated = windows.compute(client, (key, existing) -> existing == null || existing.minute() != minute
                ? new Window(minute, 1)
                : new Window(minute, existing.count() + 1));

        if (updated.count() > properties.rateLimitPerMinute()) {
            long retryAfter = WINDOW_SECONDS - (clock.instant().getEpochSecond() % WINDOW_SECONDS);
            reject(request, response, Math.max(1, retryAfter));
            return;
        }
        chain.doFilter(request, response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, long retryAfter)
            throws IOException {
        ProblemDetail problem = ApiProblem.of(HttpStatus.TOO_MANY_REQUESTS, "rate_limited",
                "Demo mode allows " + properties.rateLimitPerMinute()
                        + " mutating requests per minute per IP; retry in " + retryAfter + " s.",
                requestId(request));
        response.setStatus(problem.getStatus());
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getOutputStream(), problem);
    }

    private String clientKey(HttpServletRequest request) {
        if (properties.trustForwardedFor()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
        }
        return request.getRemoteAddr();
    }

    private String requestId(HttpServletRequest request) {
        Object existing = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        if (existing != null) {
            return existing.toString();
        }
        // The correlation filter may not have run yet at this order; still answer with a real id.
        String generated = ids.next("req");
        request.setAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE, generated);
        return generated;
    }

    private void prune(long minute) {
        if (windows.size() < PRUNE_AT) {
            return;
        }
        windows.entrySet().removeIf(entry -> entry.getValue().minute() < minute - 1);
    }

    private static boolean isLoopback(String remoteAddress) {
        try {
            return InetAddress.getByName(remoteAddress).isLoopbackAddress();
        } catch (IOException unknown) {
            return false;
        }
    }

    /** One IP's current one-minute window. */
    private record Window(long minute, int count) {
    }
}
