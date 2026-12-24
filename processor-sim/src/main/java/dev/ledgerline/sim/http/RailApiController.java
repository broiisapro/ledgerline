package dev.ledgerline.sim.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.ProcessorEngine.Delivery;
import dev.ledgerline.sim.rail.RailEngine;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The HTTP face of the simulated bank rail, with the same conventions as {@link SimApiController}:
 * snake_case JSON and {@code {code, detail}} errors.
 *
 * <ul>
 *   <li>{@code POST /sim/v1/rail/requests}: body {@code {payer_handle, amount_minor, currency, memo?,
 *       expires_at, object_id?, merchant_ref?}}, {@code Idempotency-Key} required.
 *   <li>{@code GET /sim/v1/rail/requests/{ref}} and {@code GET /sim/v1/rail/requests?idempotency_key=}:
 *       the request as of the simulator's clock.
 *   <li>{@code POST /sim/v1/rail/requests/{ref}/accept}, {@code /decline} (the payer) and
 *       {@code /cancel} (the merchant): repeating the action that closed the request answers
 *       {@code 200} again; a different one answers {@code 409 request_closed}.
 *   <li>{@code GET /sim/v1/rail/settlements/{yyyy-mm-dd}.csv}: the rail settlement file.
 * </ul>
 *
 * <p>Every request answer is {@code {rail_ref, idempotency_key, object_id, merchant_ref, payer_handle,
 * amount_minor, currency, memo, status, decline_code, created_at, expires_at, resolved_at}} plus
 * {@code delivery} on the answer to a {@code POST}.
 */
@RestController
@RequestMapping("/sim/v1/rail")
class RailApiController {

    private final RailEngine engine;
    private final SimProperties properties;

    RailApiController(RailEngine engine, SimProperties properties) {
        this.engine = engine;
        this.properties = properties;
    }

    @PostMapping("/requests")
    MoneyRequestDto create(@RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                           @RequestBody CreateMoneyRequestDto body) {
        return deliver(engine.create(new RailEngine.CreateRequest(
                SimApiController.requireIdempotencyKey(idempotencyKey),
                SimApiController.requireText(body.payerHandle(), "payer_handle"),
                SimApiController.requireAmount(body.amountMinor()),
                requireCad(body.currency()),
                body.memo(),
                requireInstant(body.expiresAt()),
                body.objectId(), body.merchantRef())));
    }

    @GetMapping("/requests/{ref}")
    MoneyRequestDto byRef(@PathVariable String ref) {
        return engine.byRef(ref).map(request -> MoneyRequestDto.from(request, null))
                .orElseThrow(() -> unknownRequest(ref));
    }

    @GetMapping("/requests")
    MoneyRequestDto byIdempotencyKey(
            @RequestParam(name = "idempotency_key", required = false) String idempotencyKey) {
        String key = SimApiController.requireText(idempotencyKey, "idempotency_key");
        return engine.byIdempotencyKey(key).map(request -> MoneyRequestDto.from(request, null))
                .orElseThrow(() -> SimApiController.notFound("no money request for idempotency key " + key));
    }

    @PostMapping("/requests/{ref}/accept")
    MoneyRequestDto accept(@PathVariable String ref) {
        return act(ref, engine.accept(ref));
    }

    @PostMapping("/requests/{ref}/decline")
    MoneyRequestDto decline(@PathVariable String ref) {
        return act(ref, engine.decline(ref));
    }

    @PostMapping("/requests/{ref}/cancel")
    MoneyRequestDto cancel(@PathVariable String ref) {
        return act(ref, engine.cancel(ref));
    }

    @GetMapping(value = "/settlements/{date}.csv", produces = "text/csv;charset=UTF-8")
    ResponseEntity<String> settlement(@PathVariable String date) {
        LocalDate businessDate;
        try {
            businessDate = LocalDate.parse(date);
        } catch (DateTimeParseException failure) {
            throw invalid("settlement date must be yyyy-mm-dd: " + date);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(engine.settlementCsv(businessDate));
    }

    private MoneyRequestDto act(String ref, Optional<RailEngine.Result> outcome) {
        RailEngine.Result result = outcome.orElseThrow(() -> unknownRequest(ref));
        if (!result.applied()) {
            throw new SimApiException(HttpStatus.CONFLICT, "request_closed",
                    "the money request is already " + lower(result.request().status()));
        }
        return deliver(result);
    }

    private MoneyRequestDto deliver(RailEngine.Result result) {
        if (result.delivery() == Delivery.SERVER_ERROR) {
            throw new SimApiException(HttpStatus.INTERNAL_SERVER_ERROR, "rail_error",
                    "the rail answered with a server error; the operation was still recorded");
        }
        if (result.delivery() == Delivery.TIMED_OUT) {
            SimApiController.hold(properties.delays().timeoutHoldMs());
        }
        return MoneyRequestDto.from(result.request(), lower(result.delivery()));
    }

    private static CurrencyCode requireCad(String value) {
        CurrencyCode currency = SimApiController.requireCurrency(value);
        if (currency != CurrencyCode.CAD) {
            throw invalid("the rail carries CAD only: " + value);
        }
        return currency;
    }

    private static Instant requireInstant(String value) {
        String text = SimApiController.requireText(value, "expires_at");
        try {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(text, Instant::from);
        } catch (DateTimeException failure) {
            throw invalid("expires_at must be an RFC 3339 timestamp: " + text);
        }
    }

    private static SimApiException invalid(String detail) {
        return new SimApiException(HttpStatus.BAD_REQUEST, "invalid_request", detail);
    }

    private static SimApiException unknownRequest(String ref) {
        return SimApiController.notFound("no money request with reference " + ref);
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    record CreateMoneyRequestDto(String payerHandle, Long amountMinor, String currency, String memo,
                                 String expiresAt, String objectId, String merchantRef) {
    }

    record MoneyRequestDto(String railRef, String idempotencyKey, String objectId, String merchantRef,
                           String payerHandle, Long amountMinor, String currency, String memo, String status,
                           String declineCode, String createdAt, String expiresAt, String resolvedAt,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String delivery) {

        static MoneyRequestDto from(RailEngine.MoneyRequest request, String delivery) {
            return new MoneyRequestDto(request.railRef(), request.idempotencyKey(), request.objectId(),
                    request.merchantRef(), request.payerHandle(), request.amountMinor(),
                    request.currency().name(), request.memo(), lower(request.status()), request.declineCode(),
                    instant(request.createdAt()), instant(request.expiresAt()), instant(request.resolvedAt()),
                    delivery);
        }

        private static String instant(Instant value) {
            return value == null ? null : DateTimeFormatter.ISO_INSTANT.format(value);
        }
    }
}
