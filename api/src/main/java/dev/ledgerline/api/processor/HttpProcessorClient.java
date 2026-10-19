package dev.ledgerline.api.processor;

import dev.ledgerline.core.CurrencyCode;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/**
 * The HTTP adapter (decision K17): talks to the simulator service's {@code /sim/v1} with the JDK
 * {@link HttpClient}, connect and read timeouts from {@code ledgerline.processor.*}.
 *
 * <p>Mapping: a 200 answer maps by {@code outcome}/{@code delivery}; a timeout, connection error or
 * 5xx maps to {@code Unknown(errorClass)} and never to {@code Declined} (FR-1.14); a 4xx maps to
 * {@code Declined} with the sim's error code, which only happens for a caller bug the adapter cannot
 * produce. The adapter never retries: every call carries the caller's deterministic idempotency key,
 * and a retry with the same key is always safe while a new key is forbidden.
 *
 * <p>{@code lookup}, {@code events} and {@code settlement} have no {@code Unknown} variant in the
 * frozen port, so a transport failure there throws {@link ProcessorClientException} for the caller
 * (the recovery worker and the reconciliation run) to retry on their own schedule.
 */
public final class HttpProcessorClient implements ProcessorClient {

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();

    private final URI baseUrl;
    private final Duration readTimeout;
    private final HttpClient http;

    public HttpProcessorClient(URI baseUrl, Duration connectTimeout, Duration readTimeout) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        this.readTimeout = Objects.requireNonNull(readTimeout, "readTimeout");
        this.http = HttpClient.newBuilder()
                .connectTimeout(Objects.requireNonNull(connectTimeout, "connectTimeout"))
                .build();
    }

    @Override
    public ChargeOutcome charge(ChargeRequest request, String processorIdempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        Response response;
        try {
            response = call("POST", "/sim/v1/charges", processorIdempotencyKey, new ChargeBody(
                    request.amountMinor(), request.currency(), request.paymentMethod(),
                    request.objectId(), merchantRef(request.metadata()), request.description()));
        } catch (ProcessorClientException transport) {
            return new ChargeOutcome.Unknown(transport.errorClass());
        }
        if (response.status() == 200) {
            ResultBody result = read(response.body(), ResultBody.class);
            return switch (result.outcome()) {
                case "approved" -> delivered(result)
                        ? new ChargeOutcome.Approved(result.processorRef(), result.processorFeeMinor())
                        : new ChargeOutcome.Unknown(deliveryErrorClass(result));
                case "declined" -> new ChargeOutcome.Declined(result.declineCode());
                default -> new ChargeOutcome.Unknown("unexpected_outcome");
            };
        }
        if (response.status() >= 400 && response.status() < 500) {
            return new ChargeOutcome.Declined(errorCode(response));
        }
        return new ChargeOutcome.Unknown("http_" + response.status());
    }

    @Override
    public RefundOutcome refund(String chargeRef, long amountMinor, CurrencyCode currency,
                                String processorIdempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        Response response;
        try {
            response = call("POST", "/sim/v1/refunds", processorIdempotencyKey,
                    new RefundBody(amountMinor, currency, chargeRef));
        } catch (ProcessorClientException transport) {
            return new RefundOutcome.Unknown(transport.errorClass());
        }
        if (response.status() == 200) {
            ResultBody result = read(response.body(), ResultBody.class);
            return switch (result.outcome()) {
                case "approved" -> delivered(result)
                        ? new RefundOutcome.Approved(result.processorRef(), result.processorFeeMinor())
                        : new RefundOutcome.Unknown(deliveryErrorClass(result));
                case "declined" -> new RefundOutcome.Declined(result.declineCode());
                default -> new RefundOutcome.Unknown("unexpected_outcome");
            };
        }
        if (response.status() >= 400 && response.status() < 500) {
            return new RefundOutcome.Declined(errorCode(response));
        }
        return new RefundOutcome.Unknown("http_" + response.status());
    }

    @Override
    public Optional<ChargeStatus> lookup(String processorIdempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        Response response = call("GET",
                "/sim/v1/charges?idempotency_key=" + encode(processorIdempotencyKey), null, null);
        if (response.status() == 404) {
            return Optional.empty();
        }
        requireOk(response, "lookup");
        ChargeLookupBody charge = read(response.body(), ChargeLookupBody.class);
        return Optional.of(new ChargeStatus(
                charge.processorRef(),
                "approved".equals(charge.outcome()) ? ProcessorOutcome.APPROVED : ProcessorOutcome.DECLINED,
                charge.declineCode(),
                charge.processorFeeMinor()));
    }

    @Override
    public PayoutOutcome payout(PayoutRequest request, String processorIdempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        Response response;
        try {
            // object_id fills the payout event's object_id (the settlement row's ledgerline_object_id
            // in embedded mode), so the feed can match the event to the payout in both modes
            response = call("POST", "/sim/v1/payouts", processorIdempotencyKey, new PayoutBody(
                    request.amountMinor(), request.currency(), request.merchantRef(), request.payoutId(),
                    request.merchantRef()));
        } catch (ProcessorClientException transport) {
            return new PayoutOutcome.Unknown(transport.errorClass());
        }
        if (response.status() == 200) {
            ResultBody result = read(response.body(), ResultBody.class);
            if (!delivered(result)) {
                return new PayoutOutcome.Unknown(deliveryErrorClass(result));
            }
            return switch (result.outcome()) {
                case "approved" -> new PayoutOutcome.Paid(result.processorRef());
                case "failed" -> new PayoutOutcome.Failed(result.declineCode());
                case "pending" -> new PayoutOutcome.Unknown("pending");
                case "declined" -> new PayoutOutcome.Failed(result.declineCode());
                default -> new PayoutOutcome.Unknown("unexpected_outcome");
            };
        }
        return new PayoutOutcome.Unknown("http_" + response.status());
    }

    @Override
    public EventPage events(String afterCursor, int limit) {
        ProcessorTransactions.ensureNoTransaction();
        String path = "/sim/v1/events?limit=" + limit
                + (afterCursor == null || afterCursor.isBlank() ? "" : "&after=" + encode(afterCursor));
        Response response = call("GET", path, null, null);
        requireOk(response, "event feed");
        EventPageBody page = read(response.body(), EventPageBody.class);
        return new EventPage(
                page.events().stream()
                        .map(event -> new ProcessorEvent(event.id(), event.type(),
                                Instant.parse(event.occurredAt()), event.data()))
                        .toList(),
                page.nextCursor());
    }

    @Override
    public SettlementFile settlement(LocalDate businessDateUtc) {
        ProcessorTransactions.ensureNoTransaction();
        Response response = call("GET", "/sim/v1/settlements/" + businessDateUtc + ".csv", null, null);
        requireOk(response, "settlement file");
        return SettlementCsvParser.parse(businessDateUtc, response.body());
    }

    private Response call(String method, String path, String idempotencyKey, Object body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(baseUrl.resolve(path)).timeout(readTimeout);
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        try {
            HttpResponse<byte[]> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Response(response.statusCode(), response.body());
        } catch (HttpTimeoutException timeout) {
            throw new ProcessorClientException("timeout", "the simulator did not answer in " + readTimeout, timeout);
        } catch (ConnectException | UnresolvedAddressException unreachable) {
            throw new ProcessorClientException("connect_error",
                    "cannot reach the simulator at " + baseUrl, unreachable);
        } catch (IOException failure) {
            throw new ProcessorClientException("io_error", "the call to the simulator failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ProcessorClientException("interrupted", "the call to the simulator was interrupted",
                    interrupted);
        }
    }

    private static void requireOk(Response response, String what) {
        if (response.status() != 200) {
            throw new ProcessorClientException("http_" + response.status(),
                    "the simulator answered " + response.status() + " for the " + what);
        }
    }

    private static <T> T read(byte[] body, Class<T> type) {
        try {
            return MAPPER.readValue(body, type);
        } catch (RuntimeException malformed) {
            throw new ProcessorClientException("invalid_response",
                    "the simulator returned a body the adapter cannot parse", malformed);
        }
    }

    private static boolean delivered(ResultBody result) {
        return "delivered".equals(result.delivery());
    }

    private static String deliveryErrorClass(ResultBody result) {
        return "timed_out".equals(result.delivery()) ? "timeout" : "server_error";
    }

    private static String errorCode(Response response) {
        try {
            var body = MAPPER.readTree(response.body());
            var code = body.get("code");
            return code == null ? "http_" + response.status() : code.asString();
        } catch (RuntimeException unparseable) {
            return "http_" + response.status();
        }
    }

    private static String merchantRef(Map<String, String> metadata) {
        return metadata == null ? null : metadata.get(EmbeddedProcessorClient.MERCHANT_REF_METADATA_KEY);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private record Response(int status, byte[] body) {
    }

    private record ChargeBody(long amountMinor, CurrencyCode currency, String paymentMethod, String objectId,
                              String merchantRef, String description) {
    }

    private record RefundBody(long amountMinor, CurrencyCode currency, String chargeRef) {
    }

    private record PayoutBody(long amountMinor, CurrencyCode currency, String destinationRef, String objectId,
                              String merchantRef) {
    }

    private record ResultBody(String processorRef, String outcome, Long processorFeeMinor, String declineCode,
                              String delivery) {

        @Override
        public Long processorFeeMinor() {
            return processorFeeMinor == null ? 0 : processorFeeMinor;
        }
    }

    private record ChargeLookupBody(String processorRef, String outcome, String declineCode,
                                    Long processorFeeMinor) {

        @Override
        public Long processorFeeMinor() {
            return processorFeeMinor == null ? 0 : processorFeeMinor;
        }
    }

    private record EventBody(String id, String type, String occurredAt, Map<String, Object> data) {
    }

    private record EventPageBody(List<EventBody> events, String nextCursor) {
    }
}
