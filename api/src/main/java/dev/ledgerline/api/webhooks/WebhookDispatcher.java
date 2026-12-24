package dev.ledgerline.api.webhooks;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.versioning.ApiVersion;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The webhook dispatcher.
 *
 * <p>Delivery is claimed in a short transaction ({@code FOR UPDATE SKIP LOCKED} over due pending
 * deliveries) which pushes {@code next_attempt_at} past the send timeout, so the HTTP call itself
 * runs <em>outside any transaction</em>. Recording the attempt, the next scheduled
 * time, the endpoint failure counter and any {@code endpoint.disabled} event then commits in a
 * second transaction. A crash between send and record loses nothing: the claim expires and the
 * delivery is retried with the same {@code webhook-id}, which is the event id — consumers dedupe.
 */
@Component
public class WebhookDispatcher {

    private static final Logger LOG = LoggerFactory.getLogger(WebhookDispatcher.class);

    static final String PENDING = "pending";
    static final String DELIVERED = "delivered";
    static final String FAILED = "failed";
    static final String ACTIVE = "active";
    static final String DISABLED = "disabled";

    /** Five consecutive failed deliveries disable the endpoint. */
    static final int DISABLE_AFTER_CONSECUTIVE_FAILURES = 5;
    static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);
    static final Duration CLAIM_LEASE = SEND_TIMEOUT.plusSeconds(5);
    static final int RESPONSE_EXCERPT_BYTES = 2048;

    private final DSLContext dsl;
    private final MerchantLedgers ledgers;
    private final Clock clock;
    private final IdGenerator ids;
    private final WebhookSigner signer;
    private final WebhookEnvelopeRenderer renderer;
    private final WebhookSecretCipher cipher;
    private final ReplacedWebhookSecrets replacedSecrets;
    private final WebhookSchedule schedule;
    private final EventPublisher publisher;
    private final MeterRegistry metrics;
    private final HttpClient http;
    private final int batchSize;

    public WebhookDispatcher(DSLContext dsl, MerchantLedgers ledgers, Clock clock, IdGenerator ids,
            WebhookSigner signer, WebhookEnvelopeRenderer renderer, WebhookSecretCipher cipher,
            ReplacedWebhookSecrets replacedSecrets, WebhookSchedule schedule, EventPublisher publisher,
            MeterRegistry metrics, WebhookProperties properties) {
        this.dsl = dsl;
        this.ledgers = ledgers;
        this.clock = clock;
        this.ids = ids;
        this.signer = signer;
        this.renderer = renderer;
        this.cipher = cipher;
        this.replacedSecrets = replacedSecrets;
        this.schedule = schedule;
        this.publisher = publisher;
        this.metrics = metrics;
        this.batchSize = properties.dispatcher().batchSize();
        this.http = HttpClient.newBuilder()
                .connectTimeout(SEND_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Claims and sends at most one batch of due deliveries; returns how many were attempted. */
    public int dispatchDue() {
        List<ClaimedDelivery> claimed = claimDue();
        for (ClaimedDelivery delivery : claimed) {
            AttemptResult result = attempt(delivery);
            try {
                record(delivery, result);
            } catch (ConcurrencyConflictException conflict) {
                LOG.warn("could not record the attempt of webhook delivery {}; it is sent again once its claim "
                        + "runs out", delivery.deliveryId(), conflict);
            }
        }
        return claimed.size();
    }

    /**
     * Claims due deliveries in their own transaction and leases them past the send timeout, so a
     * concurrent dispatcher skips them and a crash releases them for the next poll.
     */
    public List<ClaimedDelivery> claimDue() {
        return ledgers.inRetryingTransaction(() -> {
            OffsetDateTime now = now();
            Field<String> deliveryId = WEBHOOK_DELIVERIES.ID.as("delivery_id");
            Field<String> endpointId = WEBHOOK_ENDPOINTS.ID.as("endpoint_id");
            Field<String> eventId = OUTBOX_EVENTS.ID.as("event_id");
            var rows = dsl.select(deliveryId, WEBHOOK_DELIVERIES.ATTEMPT_COUNT,
                            endpointId, WEBHOOK_ENDPOINTS.URL, WEBHOOK_ENDPOINTS.SECRET_ENC,
                            WEBHOOK_ENDPOINTS.API_VERSION, WEBHOOK_ENDPOINTS.MERCHANT_ID,
                            eventId, OUTBOX_EVENTS.TYPE, OUTBOX_EVENTS.AGGREGATE_TYPE,
                            OUTBOX_EVENTS.API_OBJECT, OUTBOX_EVENTS.OCCURRED_AT)
                    .from(WEBHOOK_DELIVERIES)
                    .join(WEBHOOK_ENDPOINTS).on(WEBHOOK_ENDPOINTS.ID.eq(WEBHOOK_DELIVERIES.ENDPOINT_ID))
                    .join(OUTBOX_EVENTS).on(OUTBOX_EVENTS.ID.eq(WEBHOOK_DELIVERIES.EVENT_ID))
                    .where(WEBHOOK_DELIVERIES.STATUS.eq(PENDING)
                            .and(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT.le(now))
                            .and(WEBHOOK_ENDPOINTS.STATUS.eq(ACTIVE)))
                    .orderBy(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, deliveryId)
                    .limit(batchSize)
                    .forUpdate().of(WEBHOOK_DELIVERIES).skipLocked()
                    .fetch();
            Map<String, List<byte[]>> replaced = replacedSecrets.unexpired(rows.intoSet(endpointId), now);
            List<ClaimedDelivery> claimed = new ArrayList<>(rows.size());
            for (Record row : rows) {
                String id = row.get(deliveryId);
                dsl.update(WEBHOOK_DELIVERIES)
                        .set(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, now.plus(CLAIM_LEASE))
                        .where(WEBHOOK_DELIVERIES.ID.eq(id))
                        .execute();
                claimed.add(new ClaimedDelivery(id, row.get(endpointId), row.get(WEBHOOK_ENDPOINTS.URL),
                        signingSecrets(row.get(WEBHOOK_ENDPOINTS.SECRET_ENC),
                                replaced.getOrDefault(row.get(endpointId), List.of())),
                        row.get(WEBHOOK_ENDPOINTS.API_VERSION), row.get(WEBHOOK_ENDPOINTS.MERCHANT_ID),
                        row.get(eventId), row.get(OUTBOX_EVENTS.TYPE), row.get(OUTBOX_EVENTS.AGGREGATE_TYPE),
                        row.get(OUTBOX_EVENTS.API_OBJECT).data(),
                        row.get(OUTBOX_EVENTS.OCCURRED_AT).toInstant(),
                        row.get(WEBHOOK_DELIVERIES.ATTEMPT_COUNT)));
            }
            return claimed;
        });
    }

    /** Every secret a receiver may still be using, the current one first. */
    private List<byte[]> signingSecrets(byte[] currentCiphertext, List<byte[]> replaced) {
        List<byte[]> secrets = new ArrayList<>(replaced.size() + 1);
        secrets.add(cipher.decrypt(currentCiphertext));
        secrets.addAll(replaced);
        return List.copyOf(secrets);
    }

    /** Sends one delivery: render, sign, POST with a 10 s timeout. Never runs in a transaction. */
    public AttemptResult attempt(ClaimedDelivery delivery) {
        byte[] body = renderer.render(delivery.eventId(), delivery.eventType(), delivery.canonicalObject(),
                delivery.occurredAt(), endpointVersion(delivery));
        long timestamp = clock.instant().getEpochSecond();
        String signature = signer.sign(delivery.eventId(), timestamp, body, delivery.secrets());
        long startedAt = System.nanoTime();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(delivery.url()))
                    .timeout(SEND_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("webhook-id", delivery.eventId())
                    .header("webhook-timestamp", Long.toString(timestamp))
                    .header("webhook-signature", signature)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return AttemptResult.responded(response.statusCode(), elapsedMillis(startedAt), excerpt(response.body()));
        } catch (HttpTimeoutException timeout) {
            return AttemptResult.transportFailure("timeout", elapsedMillis(startedAt));
        } catch (IOException connection) {
            return AttemptResult.transportFailure("connection_error", elapsedMillis(startedAt));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return AttemptResult.transportFailure("connection_error", elapsedMillis(startedAt));
        } catch (IllegalArgumentException malformedUrl) {
            return AttemptResult.transportFailure("connection_error", elapsedMillis(startedAt));
        }
    }

    /** The endpoint's pinned version, or LATEST if a stored value is somehow not published. */
    private static ApiVersion endpointVersion(ClaimedDelivery delivery) {
        return ApiVersion.parse(delivery.apiVersion()).orElse(ApiVersion.LATEST);
    }

    /** Records the attempt and its consequences in one transaction, and counts it once that is committed. */
    public void record(ClaimedDelivery delivery, AttemptResult result) {
        String status = ledgers.inRetryingTransaction(() -> recordWithinTransaction(delivery, result));
        metrics.counter("ledgerline.webhooks.attempts", "outcome", result.outcome()).increment();
        if (FAILED.equals(status)) {
            metrics.counter("ledgerline.webhooks.deliveries", "outcome", "failed").increment();
        }
    }

    /** Returns the delivery's status after this attempt. */
    private String recordWithinTransaction(ClaimedDelivery delivery, AttemptResult result) {
        OffsetDateTime now = now();
        int attemptNumber = delivery.attemptCount() + 1;
        dsl.insertInto(WEBHOOK_ATTEMPTS)
                .columns(WEBHOOK_ATTEMPTS.ID, WEBHOOK_ATTEMPTS.DELIVERY_ID, WEBHOOK_ATTEMPTS.ATTEMPT_NO,
                        WEBHOOK_ATTEMPTS.REQUESTED_AT, WEBHOOK_ATTEMPTS.STATUS_CODE, WEBHOOK_ATTEMPTS.LATENCY_MS,
                        WEBHOOK_ATTEMPTS.RESPONSE_EXCERPT, WEBHOOK_ATTEMPTS.ERROR_CLASS)
                .values(ids.next("wha"), delivery.deliveryId(), attemptNumber, now,
                        result.statusCode() == 0 ? null : result.statusCode(), result.latencyMs(),
                        result.responseExcerpt(), result.transportError())
                .execute();

        if (result.succeeded()) {
            dsl.update(WEBHOOK_DELIVERIES)
                    .set(WEBHOOK_DELIVERIES.STATUS, DELIVERED)
                    .set(WEBHOOK_DELIVERIES.ATTEMPT_COUNT, attemptNumber)
                    .set(WEBHOOK_DELIVERIES.LAST_ATTEMPT_AT, now)
                    .set(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, (OffsetDateTime) null)
                    .where(WEBHOOK_DELIVERIES.ID.eq(delivery.deliveryId()))
                    .execute();
            dsl.update(WEBHOOK_ENDPOINTS)
                    .set(WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES, 0)
                    .where(WEBHOOK_ENDPOINTS.ID.eq(delivery.endpointId())
                            .and(WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES.ne(0)))
                    .execute();
            return DELIVERED;
        }

        Optional<Duration> next = schedule.delayAfter(attemptNumber);
        if (next.isPresent()) {
            dsl.update(WEBHOOK_DELIVERIES)
                    .set(WEBHOOK_DELIVERIES.STATUS, PENDING)
                    .set(WEBHOOK_DELIVERIES.ATTEMPT_COUNT, attemptNumber)
                    .set(WEBHOOK_DELIVERIES.LAST_ATTEMPT_AT, now)
                    .set(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, now.plus(next.get()))
                    .where(WEBHOOK_DELIVERIES.ID.eq(delivery.deliveryId()))
                    .execute();
            return PENDING;
        }

        dsl.update(WEBHOOK_DELIVERIES)
                .set(WEBHOOK_DELIVERIES.STATUS, FAILED)
                .set(WEBHOOK_DELIVERIES.ATTEMPT_COUNT, attemptNumber)
                .set(WEBHOOK_DELIVERIES.LAST_ATTEMPT_AT, now)
                .set(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, (OffsetDateTime) null)
                .where(WEBHOOK_DELIVERIES.ID.eq(delivery.deliveryId()))
                .execute();
        Integer consecutiveFailures = dsl.update(WEBHOOK_ENDPOINTS)
                .set(WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES, WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES.plus(1))
                .where(WEBHOOK_ENDPOINTS.ID.eq(delivery.endpointId()))
                .returning(WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES)
                .fetchOne(WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES);
        if (consecutiveFailures != null && consecutiveFailures >= DISABLE_AFTER_CONSECUTIVE_FAILURES) {
            disableEndpoint(delivery, now);
        }
        return FAILED;
    }

    private void disableEndpoint(ClaimedDelivery delivery, OffsetDateTime now) {
        int disabled = dsl.update(WEBHOOK_ENDPOINTS)
                .set(WEBHOOK_ENDPOINTS.STATUS, DISABLED)
                .set(WEBHOOK_ENDPOINTS.DISABLED_AT, now)
                .where(WEBHOOK_ENDPOINTS.ID.eq(delivery.endpointId())
                        .and(WEBHOOK_ENDPOINTS.STATUS.eq(ACTIVE)))
                .execute();
        if (disabled != 1) {
            return;
        }
        Record endpoint = dsl.selectFrom(WEBHOOK_ENDPOINTS)
                .where(WEBHOOK_ENDPOINTS.ID.eq(delivery.endpointId()))
                .fetchOne();
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("id", endpoint.get(WEBHOOK_ENDPOINTS.ID));
        canonical.put("url", endpoint.get(WEBHOOK_ENDPOINTS.URL));
        canonical.put("enabled_events", List.of(endpoint.get(WEBHOOK_ENDPOINTS.ENABLED_EVENTS)));
        canonical.put("api_version", endpoint.get(WEBHOOK_ENDPOINTS.API_VERSION));
        canonical.put("status", DISABLED);
        canonical.put("created_at", DateTimeFormatter.ISO_INSTANT
                .format(endpoint.get(WEBHOOK_ENDPOINTS.CREATED_AT).toInstant()));
        publisher.publish(new DomainEvent("endpoint.disabled", "webhook_endpoint", delivery.endpointId(),
                new MerchantId(delivery.merchantId()), canonical, clock.instant()));
    }

    private static String excerpt(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        return new String(body, 0, Math.min(body.length, RESPONSE_EXCERPT_BYTES), StandardCharsets.UTF_8);
    }

    private static int elapsedMillis(long startedAt) {
        return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - startedAt) / 1_000_000);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /**
     * One claimed delivery, with everything the send and the record need; the signing secrets
     * are decrypted for the attempt and never logged.
     */
    public record ClaimedDelivery(String deliveryId, String endpointId, String url, List<byte[]> secrets,
            String apiVersion, String merchantId, String eventId, String eventType, String aggregateType,
            String canonicalObject, Instant occurredAt, int attemptCount) {
    }

    /** What one HTTP attempt produced; {@code statusCode} is 0 when no response arrived. */
    public record AttemptResult(int statusCode, int latencyMs, String responseExcerpt, String transportError) {

        static AttemptResult responded(int statusCode, int latencyMs, String responseExcerpt) {
            return new AttemptResult(statusCode, latencyMs, responseExcerpt, null);
        }

        static AttemptResult transportFailure(String errorClass, int latencyMs) {
            return new AttemptResult(0, latencyMs, null, errorClass);
        }

        public boolean succeeded() {
            return statusCode >= 200 && statusCode < 300;
        }

        public String errorClass() {
            if (transportError != null) {
                return transportError;
            }
            return statusCode >= 500 ? "server_error" : "client_error";
        }

        public String outcome() {
            return succeeded() ? "success" : errorClass();
        }
    }
}
