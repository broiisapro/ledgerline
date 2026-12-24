package dev.ledgerline.api.webhooks;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.auth.InvalidStateTransitionException;
import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The webhook endpoint and delivery management behind FR-1.20 (the contract's
 * {@code /v1/webhook_endpoints*} operations): create (secret returned once), rotate the secret, list,
 * get, update, list deliveries and manually retry a delivery.
 *
 * <p>Every query is scoped by the authenticated merchant, so another merchant's id is
 * indistinguishable from a nonexistent one and answers {@code 404} (FR-1.22, decision K10). The
 * API's status words are the contract's ({@code enabled}/{@code disabled}, {@code succeeded}); the
 * stored values keep the schema's vocabulary ({@code active}, {@code delivered}) and are mapped at
 * this boundary.
 */
@Component
public class WebhookEndpointService {

    /** Contract status of an endpoint that receives deliveries. */
    public static final String ENABLED = "enabled";
    /** Contract status of an endpoint that does not. */
    public static final String DISABLED = "disabled";

    /** Stored status of an endpoint that receives deliveries. */
    static final String ACTIVE = "active";

    private static final String PENDING = "pending";
    private static final String DELIVERED = "delivered";
    private static final String FAILED = "failed";

    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 100;

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final WebhookSecretCipher cipher;
    private final ReplacedWebhookSecrets replacedSecrets;
    private final WebhookProperties properties;

    public WebhookEndpointService(DSLContext dsl, IdGenerator ids, Clock clock, WebhookSecretCipher cipher,
            ReplacedWebhookSecrets replacedSecrets, WebhookProperties properties) {
        this.dsl = dsl;
        this.ids = ids;
        this.clock = clock;
        this.cipher = cipher;
        this.replacedSecrets = replacedSecrets;
        this.properties = properties;
    }

    /** Registers an endpoint; the returned {@code secret} is the only time it leaves the system. */
    public StoredEndpoint create(MerchantId merchant, String url, List<String> enabledEvents, ApiVersion apiVersion) {
        validateUrl(url, properties.allowInsecureUrls());
        String id = ids.next("whe");
        String secret = WebhookSecrets.newSecret();
        OffsetDateTime now = now();
        dsl.insertInto(WEBHOOK_ENDPOINTS)
                .columns(WEBHOOK_ENDPOINTS.ID, WEBHOOK_ENDPOINTS.MERCHANT_ID, WEBHOOK_ENDPOINTS.URL,
                        WEBHOOK_ENDPOINTS.ENABLED_EVENTS, WEBHOOK_ENDPOINTS.API_VERSION, WEBHOOK_ENDPOINTS.SECRET_ENC,
                        WEBHOOK_ENDPOINTS.STATUS, WEBHOOK_ENDPOINTS.CREATED_AT)
                .values(id, merchant.value(), url, enabledEvents.toArray(String[]::new), apiVersion.value(),
                        cipher.encrypt(WebhookSecrets.decode(secret)), ACTIVE, now)
                .execute();
        return new StoredEndpoint(id, url, enabledEvents, apiVersion.value(), ENABLED, now.toInstant(), secret, null);
    }

    /**
     * Replaces the signing secret. The returned {@code secret} is the only time the new one leaves
     * the system, and the old one keeps signing until {@code previousSecretExpiresAt}.
     */
    // a 404 is stored under the request's key in the surrounding transaction, so it must not undo it
    @Transactional(noRollbackFor = NotFoundException.class)
    public StoredEndpoint rotateSecret(MerchantId merchant, String id) {
        // the lock makes two rotations at once replace one another in turn, so neither old secret is lost
        Record row = dsl.selectFrom(WEBHOOK_ENDPOINTS)
                .where(WEBHOOK_ENDPOINTS.ID.eq(id).and(WEBHOOK_ENDPOINTS.MERCHANT_ID.eq(merchant.value())))
                .forUpdate()
                .fetchOptional()
                .orElseThrow(() -> notFound(id));
        OffsetDateTime now = now().truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime expiresAt = replacedSecrets.keep(id, row.get(WEBHOOK_ENDPOINTS.SECRET_ENC), now);
        String secret = WebhookSecrets.newSecret();
        dsl.update(WEBHOOK_ENDPOINTS)
                .set(WEBHOOK_ENDPOINTS.SECRET_ENC, cipher.encrypt(WebhookSecrets.decode(secret)))
                .where(WEBHOOK_ENDPOINTS.ID.eq(id))
                .execute();
        return endpointView(row, secret, expiresAt.toInstant());
    }

    /** The merchant's endpoints, newest first. */
    public Page<StoredEndpoint> list(MerchantId merchant, String cursor, int limit) {
        validateLimit(limit);
        Condition condition = WEBHOOK_ENDPOINTS.MERCHANT_ID.eq(merchant.value());
        if (cursor != null && !cursor.isBlank()) {
            condition = condition.and(WEBHOOK_ENDPOINTS.ID.lt(decodeCursor(cursor, "whe_")));
        }
        List<Record> rows = dsl.selectFrom(WEBHOOK_ENDPOINTS)
                .where(condition)
                .orderBy(WEBHOOK_ENDPOINTS.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean more = rows.size() > limit;
        List<Record> page = more ? rows.subList(0, limit) : rows;
        Optional<Cursor> next = more
                ? Optional.of(new Cursor(encodeCursor(page.get(page.size() - 1).get(WEBHOOK_ENDPOINTS.ID))))
                : Optional.empty();
        return new Page<>(page.stream().map(WebhookEndpointService::endpointView).toList(), next);
    }

    public StoredEndpoint get(MerchantId merchant, String id) {
        return endpointView(requireEndpoint(merchant, id));
    }

    /** Applies a partial update; fields that are null are left alone. */
    public StoredEndpoint update(MerchantId merchant, String id, String url, List<String> enabledEvents,
            Boolean enabled) {
        requireEndpoint(merchant, id);
        if (url == null && enabledEvents == null && enabled == null) {
            throw new IllegalArgumentException("at least one of url, enabled_events or enabled is required");
        }
        if (url != null) {
            validateUrl(url, properties.allowInsecureUrls());
        }
        org.jooq.UpdateQuery<Record> update = dsl.updateQuery(WEBHOOK_ENDPOINTS);
        if (url != null) {
            update.addValue(WEBHOOK_ENDPOINTS.URL, url);
        }
        if (enabledEvents != null) {
            update.addValue(WEBHOOK_ENDPOINTS.ENABLED_EVENTS, enabledEvents.toArray(String[]::new));
        }
        if (enabled != null) {
            if (enabled) {
                // re-enabling also forgets the failures that auto-disabled the endpoint
                update.addValue(WEBHOOK_ENDPOINTS.STATUS, ACTIVE);
                update.addValue(WEBHOOK_ENDPOINTS.DISABLED_AT, (OffsetDateTime) null);
                update.addValue(WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES, 0);
            } else {
                update.addValue(WEBHOOK_ENDPOINTS.STATUS, DISABLED);
                update.addValue(WEBHOOK_ENDPOINTS.DISABLED_AT, now());
            }
        }
        update.addConditions(WEBHOOK_ENDPOINTS.ID.eq(id).and(WEBHOOK_ENDPOINTS.MERCHANT_ID.eq(merchant.value())));
        update.execute();
        return get(merchant, id);
    }

    /** One endpoint's deliveries, newest first, optionally filtered by contract status. */
    public Page<StoredDelivery> deliveries(MerchantId merchant, String endpointId, String status, String cursor,
            int limit) {
        validateLimit(limit);
        requireEndpoint(merchant, endpointId);
        Condition condition = WEBHOOK_DELIVERIES.ENDPOINT_ID.eq(endpointId);
        if (status != null && !status.isBlank()) {
            condition = condition.and(WEBHOOK_DELIVERIES.STATUS.eq(storedDeliveryStatus(status)));
        }
        if (cursor != null && !cursor.isBlank()) {
            condition = condition.and(WEBHOOK_DELIVERIES.ID.lt(decodeCursor(cursor, "whd_")));
        }
        List<Record> rows = dsl.select(WEBHOOK_DELIVERIES.fields())
                .select(OUTBOX_EVENTS.TYPE)
                .from(WEBHOOK_DELIVERIES)
                .join(OUTBOX_EVENTS).on(OUTBOX_EVENTS.ID.eq(WEBHOOK_DELIVERIES.EVENT_ID))
                .where(condition)
                .orderBy(WEBHOOK_DELIVERIES.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean more = rows.size() > limit;
        List<Record> page = more ? rows.subList(0, limit) : rows;
        Map<String, List<StoredAttempt>> attempts = attemptsFor(page);
        Optional<Cursor> next = more
                ? Optional.of(new Cursor(encodeCursor(page.get(page.size() - 1).get(WEBHOOK_DELIVERIES.ID))))
                : Optional.empty();
        return new Page<>(page.stream().map(row -> deliveryView(row, attempts)).toList(), next);
    }

    /** Queues another attempt of a delivery; the event id, and so the {@code webhook-id}, is unchanged. */
    public StoredDelivery retry(MerchantId merchant, String deliveryId) {
        Record row = dsl.select(WEBHOOK_DELIVERIES.fields())
                .select(OUTBOX_EVENTS.TYPE, WEBHOOK_ENDPOINTS.MERCHANT_ID)
                .from(WEBHOOK_DELIVERIES)
                .join(WEBHOOK_ENDPOINTS).on(WEBHOOK_ENDPOINTS.ID.eq(WEBHOOK_DELIVERIES.ENDPOINT_ID))
                .join(OUTBOX_EVENTS).on(OUTBOX_EVENTS.ID.eq(WEBHOOK_DELIVERIES.EVENT_ID))
                .where(WEBHOOK_DELIVERIES.ID.eq(deliveryId)
                        .and(WEBHOOK_ENDPOINTS.MERCHANT_ID.eq(merchant.value())))
                .fetchOne();
        if (row == null) {
            throw new NotFoundException("No such webhook delivery: " + deliveryId);
        }
        if (PENDING.equals(row.get(WEBHOOK_DELIVERIES.STATUS))) {
            throw new InvalidStateTransitionException(
                    "Webhook delivery " + deliveryId + " is already queued for an attempt.");
        }
        dsl.update(WEBHOOK_DELIVERIES)
                .set(WEBHOOK_DELIVERIES.STATUS, PENDING)
                .set(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, now())
                .where(WEBHOOK_DELIVERIES.ID.eq(deliveryId))
                .execute();
        return deliveryView(dsl.select(WEBHOOK_DELIVERIES.fields())
                .select(OUTBOX_EVENTS.TYPE)
                .from(WEBHOOK_DELIVERIES)
                .join(OUTBOX_EVENTS).on(OUTBOX_EVENTS.ID.eq(WEBHOOK_DELIVERIES.EVENT_ID))
                .where(WEBHOOK_DELIVERIES.ID.eq(deliveryId))
                .fetchOne(), Map.of());
    }

    static String storedDeliveryStatus(String apiStatus) {
        return switch (apiStatus) {
            case "pending" -> PENDING;
            case "succeeded" -> DELIVERED;
            case "failed" -> FAILED;
            default -> throw new IllegalArgumentException("unknown delivery status: " + apiStatus);
        };
    }

    static String apiDeliveryStatus(String storedStatus) {
        return DELIVERED.equals(storedStatus) ? "succeeded" : storedStatus;
    }

    static String apiEndpointStatus(String storedStatus) {
        return ACTIVE.equals(storedStatus) ? ENABLED : DISABLED;
    }

    static void validateLimit(int limit) {
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between " + MIN_LIMIT + " and " + MAX_LIMIT);
        }
    }

    /**
     * The endpoint URL contract (decision K23): an absolute URL with a host, HTTPS unless
     * {@code ledgerline.webhooks.allow-insecure-urls} is on, which compose, the demo and tests set
     * for their local {@code http://webhook-sink:8090} receiver.
     */
    static void validateUrl(String url, boolean allowInsecureUrls) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("url must be a valid absolute URI");
        }
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        boolean allowedHttp = allowInsecureUrls && "http".equalsIgnoreCase(uri.getScheme());
        if (uri.getHost() == null || !(https || allowedHttp)) {
            throw new IllegalArgumentException(allowInsecureUrls
                    ? "url must be an absolute http or https URL"
                    : "url must be an absolute https URL");
        }
    }

    static String encodeCursor(String id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
    }

    static String decodeCursor(String cursor, String expectedPrefix) {
        try {
            String id = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!id.startsWith(expectedPrefix)) {
                throw new IllegalArgumentException("cursor does not name a " + expectedPrefix + " object");
            }
            return id;
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("invalid cursor");
        }
    }

    private Record requireEndpoint(MerchantId merchant, String id) {
        Record row = dsl.selectFrom(WEBHOOK_ENDPOINTS)
                .where(WEBHOOK_ENDPOINTS.ID.eq(id).and(WEBHOOK_ENDPOINTS.MERCHANT_ID.eq(merchant.value())))
                .fetchOne();
        if (row == null) {
            throw notFound(id);
        }
        return row;
    }

    private static NotFoundException notFound(String id) {
        return new NotFoundException("No such webhook endpoint: " + id);
    }

    private static StoredEndpoint endpointView(Record row) {
        return endpointView(row, null, null);
    }

    private static StoredEndpoint endpointView(Record row, String secret,
            java.time.Instant previousSecretExpiresAt) {
        return new StoredEndpoint(row.get(WEBHOOK_ENDPOINTS.ID), row.get(WEBHOOK_ENDPOINTS.URL),
                List.of(row.get(WEBHOOK_ENDPOINTS.ENABLED_EVENTS)),
                row.get(WEBHOOK_ENDPOINTS.API_VERSION),
                apiEndpointStatus(row.get(WEBHOOK_ENDPOINTS.STATUS)),
                row.get(WEBHOOK_ENDPOINTS.CREATED_AT).toInstant(), secret, previousSecretExpiresAt);
    }

    private Map<String, List<StoredAttempt>> attemptsFor(List<Record> deliveries) {
        List<String> ids = deliveries.stream().map(row -> row.get(WEBHOOK_DELIVERIES.ID)).toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, List<StoredAttempt>> attempts = new LinkedHashMap<>();
        dsl.selectFrom(WEBHOOK_ATTEMPTS)
                .where(WEBHOOK_ATTEMPTS.DELIVERY_ID.in(ids))
                .orderBy(WEBHOOK_ATTEMPTS.DELIVERY_ID, WEBHOOK_ATTEMPTS.ATTEMPT_NO)
                .fetch()
                .forEach(row -> attempts
                        .computeIfAbsent(row.get(WEBHOOK_ATTEMPTS.DELIVERY_ID), key -> new java.util.ArrayList<>())
                        .add(new StoredAttempt(row.get(WEBHOOK_ATTEMPTS.ATTEMPT_NO),
                                row.get(WEBHOOK_ATTEMPTS.REQUESTED_AT).toInstant(),
                                row.get(WEBHOOK_ATTEMPTS.STATUS_CODE), row.get(WEBHOOK_ATTEMPTS.LATENCY_MS),
                                row.get(WEBHOOK_ATTEMPTS.ERROR_CLASS), row.get(WEBHOOK_ATTEMPTS.RESPONSE_EXCERPT))));
        return attempts;
    }

    private static StoredDelivery deliveryView(Record row, Map<String, List<StoredAttempt>> attempts) {
        String id = row.get(WEBHOOK_DELIVERIES.ID);
        String status = row.get(WEBHOOK_DELIVERIES.STATUS);
        return new StoredDelivery(id, row.get(WEBHOOK_DELIVERIES.ENDPOINT_ID), row.get(WEBHOOK_DELIVERIES.EVENT_ID),
                row.get(OUTBOX_EVENTS.TYPE), apiDeliveryStatus(status), row.get(WEBHOOK_DELIVERIES.ATTEMPT_COUNT),
                instant(row.get(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT)),
                DELIVERED.equals(status) ? instant(row.get(WEBHOOK_DELIVERIES.LAST_ATTEMPT_AT)) : null,
                row.get(WEBHOOK_DELIVERIES.CREATED_AT).toInstant(),
                attempts.getOrDefault(id, List.of()));
    }

    private static java.time.Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /**
     * A stored endpoint. {@code secret} is non-null only on the create and rotate responses, and
     * {@code previousSecretExpiresAt} only on the rotate response; both are omitted everywhere else.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StoredEndpoint(String id, String url, List<String> enabledEvents, String apiVersion, String status,
            java.time.Instant createdAt, String secret, java.time.Instant previousSecretExpiresAt) {
    }

    /** A stored delivery in the contract's vocabulary. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StoredDelivery(String id, String endpointId, String eventId, String type, String status,
            int attemptCount, java.time.Instant nextAttemptAt, java.time.Instant deliveredAt,
            java.time.Instant createdAt, List<StoredAttempt> attempts) {
    }

    /** One logged attempt of a delivery. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StoredAttempt(int attempt, java.time.Instant attemptedAt, Integer statusCode, Integer latencyMs,
            String error, String responseSnippet) {
    }
}
