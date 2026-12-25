package dev.ledgerline.api.rails;

import dev.ledgerline.api.processor.ProcessorClient.SettlementFile;
import dev.ledgerline.api.processor.ProcessorTransactions;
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
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/**
 * The HTTP adapter: talks to the simulator service's {@code /sim/v1/rail}. A timeout, a connection
 * error, a 5xx or an unreadable answer to create or cancel is {@code Unknown}, because the rail may
 * have acted; the same failures on a read throw {@link RailClientException}. It never retries.
 */
public final class HttpRailClient implements RailClient {

    private static final String REQUESTS = "/sim/v1/rail/requests";

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final URI baseUrl;
    private final Duration readTimeout;
    private final HttpClient http;

    public HttpRailClient(URI baseUrl, Duration connectTimeout, Duration readTimeout) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        this.readTimeout = Objects.requireNonNull(readTimeout, "readTimeout");
        this.http = HttpClient.newBuilder()
                .connectTimeout(Objects.requireNonNull(connectTimeout, "connectTimeout"))
                .build();
    }

    @Override
    public CreateOutcome create(RailRequest request, String idempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        try {
            Response response = call("POST", REQUESTS, idempotencyKey, new CreateBody(request.payerHandle(),
                    request.amountMinor(), request.currency(), request.memo(), request.expiresAt().toString(),
                    request.moneyRequestId(), request.merchantId()));
            if (response.status() == 200) {
                return new CreateOutcome.Recorded(status(response));
            }
            if (response.status() >= 400 && response.status() < 500) {
                return new CreateOutcome.Rejected(read(response, ErrorBody.class).code());
            }
            return new CreateOutcome.Unknown("http_" + response.status());
        } catch (RailClientException failure) {
            return new CreateOutcome.Unknown(failure.errorClass());
        }
    }

    @Override
    public Optional<RailStatus> lookup(String idempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        return find(REQUESTS + "?idempotency_key=" + encode(idempotencyKey));
    }

    @Override
    public CancelOutcome cancel(String railRef) {
        ProcessorTransactions.ensureNoTransaction();
        String path = REQUESTS + "/" + encode(railRef);
        try {
            Response response = call("POST", path + "/cancel", null, null);
            return switch (response.status()) {
                case 200 -> new CancelOutcome.Cancelled(status(response));
                case 404 -> new CancelOutcome.NotFound();
                // the refusal does not say when the request ended, so read the request itself
                case 409 -> find(path).<CancelOutcome>map(CancelOutcome.Closed::new)
                        .orElseGet(CancelOutcome.NotFound::new);
                default -> new CancelOutcome.Unknown("http_" + response.status());
            };
        } catch (RailClientException failure) {
            return new CancelOutcome.Unknown(failure.errorClass());
        }
    }

    @Override
    public SettlementFile settlement(LocalDate businessDateUtc) {
        ProcessorTransactions.ensureNoTransaction();
        Response response = call("GET", "/sim/v1/rail/settlements/" + businessDateUtc + ".csv", null, null);
        requireOk(response, "settlement file");
        return EmbeddedRailClient.parse(businessDateUtc, response.body());
    }

    /** The payer's side of the same simulator; a separate object, so this client can't act as the payer. */
    SimulatedPayer payer() {
        return new SimulatedPayer() {
            @Override
            public Optional<Answer> accept(String railRef) {
                return answerAsPayer("/accept", railRef);
            }

            @Override
            public Optional<Answer> decline(String railRef) {
                return answerAsPayer("/decline", railRef);
            }
        };
    }

    private Optional<SimulatedPayer.Answer> answerAsPayer(String action, String railRef) {
        String path = REQUESTS + "/" + encode(railRef);
        Response response = call("POST", path + action, null, null);
        if (response.status() == 404) {
            return Optional.empty();
        }
        if (response.status() == 409) {
            return find(path).map(status -> new SimulatedPayer.Answer(status, false));
        }
        requireOk(response, "payer's answer");
        return Optional.of(new SimulatedPayer.Answer(status(response), true));
    }

    private Optional<RailStatus> find(String path) {
        Response response = call("GET", path, null, null);
        if (response.status() == 404) {
            return Optional.empty();
        }
        requireOk(response, "lookup");
        return Optional.of(status(response));
    }

    private Response call(String method, String path, String idempotencyKey, Object body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(baseUrl.resolve(path)).timeout(readTimeout);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        try {
            HttpResponse<byte[]> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Response(response.statusCode(), response.body());
        } catch (HttpTimeoutException timeout) {
            throw new RailClientException("timeout", "the rail did not answer in " + readTimeout, timeout);
        } catch (ConnectException | UnresolvedAddressException unreachable) {
            throw new RailClientException("connect_error", "cannot reach the rail at " + baseUrl, unreachable);
        } catch (IOException failure) {
            throw new RailClientException("io_error", "the call to the rail failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RailClientException("interrupted", "the call to the rail was interrupted", interrupted);
        }
    }

    private static void requireOk(Response response, String what) {
        if (response.status() != 200) {
            throw new RailClientException("http_" + response.status(),
                    "the rail answered " + response.status() + " for the " + what, null);
        }
    }

    private static RailStatus status(Response response) {
        RequestBody body = read(response, RequestBody.class);
        try {
            return new RailStatus(body.railRef(), State.valueOf(body.status().toUpperCase(Locale.ROOT)),
                    body.declineCode(), body.resolvedAt() == null ? null : Instant.parse(body.resolvedAt()));
        } catch (RuntimeException malformed) {
            throw unreadable(malformed);
        }
    }

    private static <T> T read(Response response, Class<T> type) {
        try {
            return Objects.requireNonNull(MAPPER.readValue(response.body(), type));
        } catch (RuntimeException malformed) {
            throw unreadable(malformed);
        }
    }

    private static RailClientException unreadable(RuntimeException cause) {
        return new RailClientException("invalid_response", "the rail returned a body the adapter cannot parse",
                cause);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private record Response(int status, byte[] body) {
    }

    private record CreateBody(String payerHandle, long amountMinor, CurrencyCode currency, String memo,
                              String expiresAt, String objectId, String merchantRef) {
    }

    private record RequestBody(String railRef, String status, String declineCode, String resolvedAt) {
    }

    private record ErrorBody(String code) {
    }
}
