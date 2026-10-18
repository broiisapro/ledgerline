package dev.ledgerline.api.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts an {@code idempotency_key} into the logging context (FR-1.30), hashed.
 *
 * <p>The value is the first 16 hex characters of SHA-256(key), so log lines can be correlated
 * across a request's retries without the raw key — which is a credential-shaped value a client
 * chose — ever reaching a log file. Requests without the header leave the context untouched, and
 * the key is removed when the request ends.
 *
 * <p>This filter and {@code RequestIdFilter} together are what every JSON log line of a request
 * carries: {@code request_id} plus, when present, {@code idempotency_key}.
 */
@Component
public class IdempotencyKeyLoggingFilter extends OncePerRequestFilter {

    public static final String HEADER = "Idempotency-Key";
    public static final String MDC_KEY = "idempotency_key";

    private static final int PREFIX_LENGTH = 16;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = request.getHeader(HEADER);
        if (key == null || key.isBlank()) {
            chain.doFilter(request, response);
            return;
        }

        MDC.put(MDC_KEY, hashPrefix(key));
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    /** SHA-256(key), first {@value #PREFIX_LENGTH} hex characters: correlation without the secret. */
    public static String hashPrefix(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, PREFIX_LENGTH);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is not available in this JVM", failure);
        }
    }
}
