package dev.ledgerline.sim.http;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.ProcessorEngine;
import dev.ledgerline.sim.ProcessorEngine.Delivery;
import dev.ledgerline.sim.SimClock;
import dev.ledgerline.sim.http.SimApiDtos.AdvanceClockRequestDto;
import dev.ledgerline.sim.http.SimApiDtos.ChargeDto;
import dev.ledgerline.sim.http.SimApiDtos.ChargeRequestDto;
import dev.ledgerline.sim.http.SimApiDtos.ClockDto;
import dev.ledgerline.sim.http.SimApiDtos.ClockNowDto;
import dev.ledgerline.sim.http.SimApiDtos.EventDto;
import dev.ledgerline.sim.http.SimApiDtos.EventPageDto;
import dev.ledgerline.sim.http.SimApiDtos.FaultsDto;
import dev.ledgerline.sim.http.SimApiDtos.PayoutRequestDto;
import dev.ledgerline.sim.http.SimApiDtos.RefundRequestDto;
import dev.ledgerline.sim.http.SimApiDtos.ResultDto;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The HTTP face of the simulated processor and bank rail (FR-1.13). Internal to the project: the
 * sim is not part of {@code openapi/ledgerline.yaml}, and these shapes exist for the api's HTTP
 * adapter, the contract tests and the demo.
 *
 * <p>JSON is snake_case. All POSTs require a non-blank {@code Idempotency-Key} header; every
 * operation is idempotent on that key. Errors are {@code {"code": "...", "detail": "..."}} with
 * {@code 400} for caller errors, {@code 404} for unknown references and {@code 500} for an injected
 * 5xx (the operation is still recorded and resolvable by lookup).
 *
 * <p>Endpoints and shapes:
 *
 * <ul>
 *   <li>{@code POST /sim/v1/charges} — body {@code {amount_minor, currency, payment_method,
 *       object_id?, merchant_ref?, description?}}. The payment method is a documented test token or
 *       test PAN (an allowlisted PAN may carry {@code |MM|YYYY|CVC}). Answers
 *       {@code {processor_ref, outcome, processor_fee_minor, decline_code, delivery}} with
 *       {@code outcome} one of {@code approved|declined|pending|failed} and {@code delivery} one of
 *       {@code delivered|timed_out|server_error}. A non-allowlisted card is a normal
 *       {@code declined} answer with {@code decline_code=test_mode_only}; the api layer turns that
 *       into its own {@code 400 test_mode_only} for callers.
 *   <li>{@code POST /sim/v1/refunds} — body {@code {amount_minor, currency, charge_ref, object_id?,
 *       merchant_ref?}}; same answer shape.
 *   <li>{@code POST /sim/v1/payouts} — body {@code {amount_minor, currency, destination_ref,
 *       object_id?, merchant_ref?}}; answers {@code pending} until the clock passes the payout delay,
 *       then {@code GET} replays and the event feed report {@code paid}/{@code failed}.
 *   <li>{@code GET /sim/v1/charges/{ref}} and {@code GET /sim/v1/charges?idempotency_key=} — the
 *       stored charge: {@code {processor_ref, idempotency_key, object_id, merchant_ref, amount_minor,
 *       currency, outcome, decline_code, processor_fee_minor, card: {brand, last4, exp_month,
 *       exp_year}, occurred_at, refunded_minor, dispute: {processor_ref, charge_ref, amount_minor,
 *       currency, opened_at, resolved_at, won, fee_minor}}}.
 *   <li>{@code GET /sim/v1/events?after=<cursor>&limit=} — {@code {events: [{id, type, occurred_at,
 *       data}], next_cursor}}; types are {@code dispute.opened|won|lost} and
 *       {@code payout.paid|failed}.
 *   <li>{@code GET /sim/v1/settlements/{yyyy-mm-dd}.csv} — the FR-1.23 settlement file as
 *       {@code text/csv;charset=UTF-8}.
 *   <li>{@code GET/PUT /sim/v1/faults} — the deterministic fault settings in the contract's
 *       {@code FaultInjection} shape ({@code decline_rate}, {@code timeout_rate}, {@code error_rate},
 *       {@code latency_p50_ms}, {@code latency_p99_ms}, {@code settlement_drop_rate},
 *       {@code settlement_duplicate_rate}, {@code settlement_amount_skew_minor},
 *       {@code settlement_phantom_count}, {@code seed}, plus
 *       {@code payout_failure_rate} for the bank rail). PUT replaces the settings; already-recorded
 *       operations keep their outcomes.
 *   <li>{@code POST /sim/v1/clock/advance} — body {@code {duration_seconds}} (1..31536000); answers
 *       {@code {now, advanced_seconds}} and makes due disputes, payouts and settlement dates
 *       visible. {@code GET /sim/v1/clock} answers the current instant as {@code {now}} without
 *       moving anything, so a restarted api can bring the simulator forward to its restored demo
 *       clock only when it is behind (decision K45).
 * </ul>
 *
 * <p>A timeout-injected call holds the response for {@code processor-sim.delays.timeout-hold-ms}
 * (bounded, on a virtual thread) before answering with the true outcome; the caller is expected to
 * time out first and resolve the outcome with {@code GET /sim/v1/charges?idempotency_key=}
 * (FR-1.14).
 */
@RestController
@RequestMapping("/sim/v1")
class SimApiController {

    private static final long MAX_CLOCK_ADVANCE_SECONDS = 31_536_000L;
    private static final int MAX_EVENT_LIMIT = 1_000;

    private final ProcessorEngine engine;
    private final SimClock clock;
    private final SimProperties properties;

    SimApiController(ProcessorEngine engine, SimClock clock, SimProperties properties) {
        this.engine = engine;
        this.clock = clock;
        this.properties = properties;
    }

    @PostMapping("/charges")
    ResultDto charge(@RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                     @RequestBody ChargeRequestDto body) {
        ProcessorEngine.Result result = engine.charge(new ProcessorEngine.ChargeRequest(
                requireIdempotencyKey(idempotencyKey),
                requireAmount(body.amountMinor()),
                requireCurrency(body.currency()),
                requireText(body.paymentMethod(), "payment_method"),
                body.objectId(), body.merchantRef(), body.description()));
        return deliver(result);
    }

    @PostMapping("/refunds")
    ResultDto refund(@RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                     @RequestBody RefundRequestDto body) {
        ProcessorEngine.Result result = engine.refund(new ProcessorEngine.RefundRequest(
                requireIdempotencyKey(idempotencyKey),
                requireText(body.chargeRef(), "charge_ref"),
                requireAmount(body.amountMinor()),
                requireCurrency(body.currency()),
                body.objectId(), body.merchantRef()));
        return deliver(result);
    }

    @PostMapping("/payouts")
    ResultDto payout(@RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                     @RequestBody PayoutRequestDto body) {
        ProcessorEngine.Result result = engine.payout(new ProcessorEngine.PayoutRequest(
                requireIdempotencyKey(idempotencyKey),
                requireAmount(body.amountMinor()),
                requireCurrency(body.currency()),
                requireText(body.destinationRef(), "destination_ref"),
                body.objectId(), body.merchantRef()));
        return deliver(result);
    }

    @GetMapping("/charges/{ref}")
    ChargeDto chargeByRef(@PathVariable String ref) {
        return engine.chargeByRef(ref).map(ChargeDto::from)
                .orElseThrow(() -> notFound("no charge with reference " + ref));
    }

    @GetMapping("/charges")
    ChargeDto chargeByIdempotencyKey(
            @RequestParam(name = "idempotency_key", required = false) String idempotencyKey) {
        String key = requireText(idempotencyKey, "idempotency_key");
        return engine.chargeByIdempotencyKey(key).map(ChargeDto::from)
                .orElseThrow(() -> notFound("no charge for idempotency key " + key));
    }

    @GetMapping("/events")
    EventPageDto events(@RequestParam(name = "after", required = false) String after,
                        @RequestParam(name = "limit", defaultValue = "100") int limit) {
        if (limit < 1 || limit > MAX_EVENT_LIMIT) {
            throw new SimApiException(HttpStatus.BAD_REQUEST, "invalid_request",
                    "limit must be between 1 and " + MAX_EVENT_LIMIT);
        }
        List<ProcessorEngine.Event> events = engine.events(after, limit + 1);
        boolean hasMore = events.size() > limit;
        List<EventDto> page = events.subList(0, Math.min(events.size(), limit)).stream()
                .map(EventDto::from).toList();
        return new EventPageDto(page, hasMore ? page.getLast().id() : null);
    }

    @GetMapping(value = "/settlements/{date}.csv", produces = "text/csv;charset=UTF-8")
    ResponseEntity<String> settlement(@PathVariable String date) {
        LocalDate businessDate;
        try {
            businessDate = LocalDate.parse(date);
        } catch (DateTimeParseException failure) {
            throw new SimApiException(HttpStatus.BAD_REQUEST, "invalid_request",
                    "settlement date must be yyyy-mm-dd: " + date);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(engine.settlementCsv(businessDate));
    }

    @GetMapping("/faults")
    FaultsDto faults() {
        return FaultsDto.from(engine.faults());
    }

    @PutMapping("/faults")
    FaultsDto updateFaults(@RequestBody FaultsDto body) {
        engine.updateFaults(body.toFaultInjection());
        return FaultsDto.from(engine.faults());
    }

    @GetMapping("/clock")
    ClockNowDto clock() {
        return new ClockNowDto(DateTimeFormatter.ISO_INSTANT.format(clock.instant()));
    }

    @PostMapping("/clock/advance")
    ClockDto advanceClock(@RequestBody AdvanceClockRequestDto body) {
        Long seconds = body.durationSeconds();
        if (seconds == null || seconds < 1 || seconds > MAX_CLOCK_ADVANCE_SECONDS) {
            throw new SimApiException(HttpStatus.BAD_REQUEST, "invalid_request",
                    "duration_seconds must be between 1 and " + MAX_CLOCK_ADVANCE_SECONDS);
        }
        clock.advance(Duration.ofSeconds(seconds));
        return new ClockDto(DateTimeFormatter.ISO_INSTANT.format(clock.instant()), seconds);
    }

    private ResultDto deliver(ProcessorEngine.Result result) {
        if (result.delivery() == Delivery.SERVER_ERROR) {
            throw new SimApiException(HttpStatus.INTERNAL_SERVER_ERROR, "processor_error",
                    "the rail answered with a server error; the operation was still recorded");
        }
        if (result.delivery() == Delivery.TIMED_OUT) {
            hold(properties.delays().timeoutHoldMs());
        }
        return ResultDto.from(result);
    }

    /** Keeps a timeout-injected response back for longer than the caller is willing to wait. */
    static void hold(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    static String requireIdempotencyKey(String value) {
        if (value == null || value.isBlank()) {
            throw new SimApiException(HttpStatus.BAD_REQUEST, "missing_idempotency_key",
                    "an Idempotency-Key header is required");
        }
        return value;
    }

    static long requireAmount(Long value) {
        if (value == null || value <= 0) {
            throw new SimApiException(HttpStatus.BAD_REQUEST, "invalid_request",
                    "amount_minor must be a positive integer");
        }
        return value;
    }

    static CurrencyCode requireCurrency(String value) {
        String currency = requireText(value, "currency");
        try {
            return CurrencyCode.valueOf(currency.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            throw new SimApiException(HttpStatus.BAD_REQUEST, "invalid_request",
                    "unsupported currency: " + currency);
        }
    }

    static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new SimApiException(HttpStatus.BAD_REQUEST, "invalid_request", name + " is required");
        }
        return value;
    }

    static SimApiException notFound(String detail) {
        return new SimApiException(HttpStatus.NOT_FOUND, "not_found", detail);
    }
}
