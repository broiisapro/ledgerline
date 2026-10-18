package dev.ledgerline.api.idempotency;

import dev.ledgerline.api.auth.MerchantPrincipal;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyRetryPolicy;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.ObjectMapper;

/**
 * The idempotency filter of FR-1.18 and decision K12. It runs after authentication — registered as
 * a plain filter with the lowest precedence, and the Spring Security chain (order -100) has already
 * resolved the merchant and rejected anonymous requests by the time this sees the request — and
 * applies to mutating methods under {@code /v1}.
 *
 * <p>Default mode wraps the rest of the request in one transaction, buffers the response, and calls
 * {@link IdempotencyStore#complete} before commit: business effect and stored response commit
 * together. A status of 500 or above rolls the effect back and releases the key. A conflict
 * (SQLSTATE {@code 40001}/{@code 40P01} or a concurrency-conflict failure) retries the whole
 * transaction with the request served from a cached body and a fresh response buffer, with
 * full-jitter backoff (base 5 ms, cap 200 ms, 8 attempts); exhaustion answers
 * {@code 503 concurrency_conflict} with {@code Retry-After: 1} and releases the key.
 *
 * <p>Managed mode: handlers marked {@link IdempotencyManaged} own their transactions and call
 * {@link IdempotencyContext#complete} from their final one, which is what a flow with an external
 * call between two transactions (the payment confirm flow) needs.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class IdempotencyFilter extends OncePerRequestFilter {

    public static final String KEY_HEADER = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    static final String VERSION_HEADER = "Ledgerline-Version";

    private static final Logger LOG = LoggerFactory.getLogger(IdempotencyFilter.class);
    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PATCH");

    private final IdempotencyStore store;
    private final TransactionHelper transactions;
    private final IdempotencyProperties properties;
    private final ConcurrencyRetryPolicy retries;
    private final RequestMappingHandlerMapping handlerMapping;
    private final ObjectMapper json;

    public IdempotencyFilter(IdempotencyStore store, TransactionHelper transactions,
            IdempotencyProperties properties, ConcurrencyRetryPolicy retries,
            @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping handlerMapping,
            ObjectMapper json) {
        this.store = store;
        this.transactions = transactions;
        this.properties = properties;
        this.retries = retries;
        this.handlerMapping = handlerMapping;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/")
                || !MUTATING_METHODS.contains(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        MerchantId merchant = authenticatedMerchant();
        if (merchant == null) {
            // the security chain already rejected anonymous /v1 requests; never claim on a guess
            chain.doFilter(request, response);
            return;
        }

        String key = request.getHeader(KEY_HEADER);
        if (key == null || key.isBlank()) {
            problem(request, response, HttpStatus.BAD_REQUEST, "idempotency_key_required",
                    "Every mutating request under /v1 requires an Idempotency-Key header.");
            return;
        }
        try {
            IdempotencyKey.validate(key);
        } catch (InvalidIdempotencyKeyException invalid) {
            problem(request, response, HttpStatus.BAD_REQUEST, "invalid_request", invalid.getMessage());
            return;
        }

        CachedBodyRequest cached = new CachedBodyRequest(request);
        String fingerprint = RequestFingerprint.of(request.getMethod(), request.getRequestURI(),
                request.getHeader(VERSION_HEADER), cached.body());

        Claim claim = store.claim(merchant, key, fingerprint, properties.lease());
        switch (claim) {
            case Claim.Replay replay -> writeStored(response, replay.response(), true);
            case Claim.Mismatch mismatch -> problem(request, response, HttpStatus.UNPROCESSABLE_ENTITY,
                    "idempotency_key_reused",
                    "This Idempotency-Key was already used with a different request fingerprint.");
            case Claim.InProgress inProgress -> problem(request, response, HttpStatus.CONFLICT,
                    "idempotency_request_in_progress",
                    "A request with this Idempotency-Key is still being processed; retry shortly.");
            case Claim.New ignored -> handleNew(request, response, cached, chain, merchant, key);
        }
    }

    private void handleNew(HttpServletRequest request, HttpServletResponse response, CachedBodyRequest cached,
            FilterChain chain, MerchantId merchant, String key) throws ServletException, IOException {
        if (isManaged(request)) {
            runManaged(request, response, cached, chain, merchant, key);
            return;
        }
        try {
            StoredResponse stored = retries.retry(
                    () -> transactions.inTransaction(() -> dispatch(cached, chain, response, merchant, key)));
            writeStored(response, stored, false);
        } catch (ServerErrorResponse serverError) {
            // the effect was rolled back with the transaction; the response is not stored
            store.release(merchant, key);
            writeStored(response, serverError.response, false);
        } catch (RuntimeException failure) {
            releaseQuietly(merchant, key);
            if (ConcurrencyRetryPolicy.isRetryable(failure)) {
                problem(request, response, HttpStatus.SERVICE_UNAVAILABLE, "concurrency_conflict",
                        "The request conflicted with concurrent writes on every attempt; retry with the same "
                                + "Idempotency-Key.");
            } else {
                LOG.error("an idempotent request failed before its response could be stored (key hash {})",
                        keyHash(key), failure);
                problem(request, response, HttpStatus.INTERNAL_SERVER_ERROR, "internal_error",
                        "The request could not be completed and no response was stored; it can be retried with the "
                                + "same Idempotency-Key.");
            }
        }
    }

    /**
     * Runs the rest of the request into a fresh buffer inside the caller's transaction; a response
     * of 500 or above throws so the transaction (and the business effect) rolls back.
     *
     * <p>The first attempt goes down the real filter chain, which a servlet can only use once. A
     * retry of a conflicted request is re-dispatched through the servlet container's
     * {@code RequestDispatcher}, which runs the handler again against the same cached request with
     * a fresh response buffer (decision K12).
     */
    private StoredResponse dispatch(CachedBodyRequest cached, FilterChain chain, HttpServletResponse response,
            MerchantId merchant, String key) {
        cached.removeAttribute(ConflictRecordingResolver.ATTRIBUTE);
        BufferedResponse buffer = new BufferedResponse(response);
        try {
            // A retry re-enters the chain: the filters already ran, so the container dispatches
            // straight to the servlet again, and the handler sees the cached request body and a
            // fresh response buffer (decision K12).
            chain.doFilter(cached, buffer);
        } catch (IOException | ServletException failure) {
            throw new DispatchFailure(failure);
        }
        Object recordedConflict = cached.getAttribute(ConflictRecordingResolver.ATTRIBUTE);
        if (recordedConflict instanceof RuntimeException conflict) {
            // MVC answered 500 and resolved the exception; the transaction must roll back and retry
            throw conflict;
        }
        StoredResponse stored = new StoredResponse(buffer.getStatus(),
                IdempotencyHeaders.allowed(buffer.headerMap()), buffer.bodyBytes());
        if (stored.status() >= 500) {
            throw new ServerErrorResponse(stored);
        }
        store.complete(merchant, key, stored);
        return stored;
    }

    private void runManaged(HttpServletRequest request, HttpServletResponse response, CachedBodyRequest cached,
            FilterChain chain, MerchantId merchant, String key) throws ServletException, IOException {
        IdempotencyContext.ManagedClaim claim = new IdempotencyContext.ManagedClaim(merchant, key);
        request.setAttribute(IdempotencyContext.ATTRIBUTE, claim);
        try {
            chain.doFilter(cached, response);
        } finally {
            request.removeAttribute(IdempotencyContext.ATTRIBUTE);
        }
        if (response.getStatus() >= 500) {
            store.release(merchant, key);
        } else if (!claim.completed) {
            LOG.warn("an idempotency-managed handler answered without storing its response; releasing the claim");
            store.release(merchant, key);
        }
    }

    private boolean isManaged(HttpServletRequest request) {
        try {
            HandlerExecutionChain chain = handlerMapping.getHandler(request);
            if (chain != null && chain.getHandler() instanceof HandlerMethod handler) {
                return handler.hasMethodAnnotation(IdempotencyManaged.class)
                        || handler.getBeanType().isAnnotationPresent(IdempotencyManaged.class);
            }
        } catch (Exception noHandlerYet) {
            // the default wrapped-transaction mode is the safe fallback
        }
        return false;
    }

    private static MerchantId authenticatedMerchant() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof MerchantPrincipal principal) {
            return principal.merchantId();
        }
        return null;
    }

    private void releaseQuietly(MerchantId merchant, String key) {
        try {
            store.release(merchant, key);
        } catch (RuntimeException releaseFailed) {
            LOG.warn("could not release an idempotency claim (key hash {})", keyHash(key), releaseFailed);
        }
    }

    private void problem(HttpServletRequest request, HttpServletResponse response, HttpStatus status,
            String code, String detail) throws IOException {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        ProblemDetail problem = ApiProblem.of(status, code, detail,
                requestId == null ? "req_unavailable" : requestId.toString());
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        if (status == HttpStatus.SERVICE_UNAVAILABLE) {
            response.setHeader("Retry-After", "1");
        }
        json.writeValue(response.getOutputStream(), problem);
    }

    private static void writeStored(HttpServletResponse response, StoredResponse stored, boolean replayed)
            throws IOException {
        response.setStatus(stored.status());
        stored.headers().forEach((name, values) -> {
            if (IdempotencyHeaders.isAllowed(name)) {
                values.forEach(value -> response.addHeader(name, value));
            }
        });
        if (replayed) {
            response.setHeader(REPLAYED_HEADER, "true");
        }
        response.getOutputStream().write(stored.body());
    }

    /** A hash of the key for logs: the raw key is never written anywhere (NoSecretsInLogs). */
    private static String keyHash(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by every JRE", impossible);
        }
    }

    /** A >= 500 response whose transaction must roll back; caught to write the response afterwards. */
    private static final class ServerErrorResponse extends RuntimeException {

        private final transient StoredResponse response;

        ServerErrorResponse(StoredResponse response) {
            super("the handler answered " + response.status() + "; rolling the business transaction back");
            this.response = response;
        }
    }

    /** A failure from the servlet pipeline, wrapped so the transaction callback can throw it. */
    private static final class DispatchFailure extends RuntimeException {

        DispatchFailure(Exception cause) {
            super(cause);
        }
    }
}
