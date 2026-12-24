package dev.ledgerline.api.web.payments;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.idempotency.IdempotencyContext;
import dev.ledgerline.api.idempotency.IdempotencyManaged;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.PaymentConfirmations;
import dev.ledgerline.api.payments.PaymentException;
import dev.ledgerline.api.payments.PaymentIntent;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.payments.PaymentTimeline;
import dev.ledgerline.api.payments.PaymentsListQuery;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PiState;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Payment intents (FR-1.10, FR-1.11): create, read, list, cancel and confirm.
 *
 * <p>The first four responses are canonical (LATEST) objects the versioning advice renders down to
 * the request's version. Confirm is {@link IdempotencyManaged}: the handler owns tx1, the processor
 * call and tx2 (decision K12), renders the response itself at the request's version and completes
 * the idempotency record inside tx2, so the effect, the event and the stored response commit
 * together (FR-1.18, FR-1.19).
 */
@RestController
@RequestMapping("/v1/payment_intents")
public class PaymentIntentsController {

    private final PaymentIntents intents;
    private final PaymentsListQuery listQuery;
    private final PaymentConfirmations confirmations;
    private final PaymentTimeline timeline;
    private final MerchantLedgers ledgers;
    private final LedgerAccounts accounts;
    private final IdempotencyContext idempotencyContext;
    private final PaymentResponseRenderer responses;
    private final CurrentMerchant currentMerchant;

    public PaymentIntentsController(PaymentIntents intents, PaymentsListQuery listQuery,
            PaymentConfirmations confirmations, PaymentTimeline timeline, MerchantLedgers ledgers,
            LedgerAccounts accounts, IdempotencyContext idempotencyContext, PaymentResponseRenderer responses,
            CurrentMerchant currentMerchant) {
        this.intents = intents;
        this.listQuery = listQuery;
        this.confirmations = confirmations;
        this.timeline = timeline;
        this.ledgers = ledgers;
        this.accounts = accounts;
        this.idempotencyContext = idempotencyContext;
        this.responses = responses;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/payment_intents}; 201 with the intent in {@code requires_payment_method}. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentIntentResponse create(@Valid @RequestBody CreatePaymentIntentRequest request) {
        MerchantId merchant = currentMerchant.require();
        // The chart of accounts exists only for the merchant's enabled currencies; an intent in any
        // other currency could never be captured, and confirming it would fail deep in the ledger.
        if (accounts.findByCode(merchant, "merchant_balance", request.currency()).isEmpty()) {
            throw PaymentException.invalidRequest(
                    "Currency " + request.currency() + " is not enabled for this merchant.");
        }
        return PaymentIntentResponse.from(intents.create(merchant, request.amountMinor(), request.currency(),
                request.description(), request.metadata()));
    }

    /** {@code GET /v1/payment_intents}; newest first, cursor-paged. */
    @GetMapping
    public PaymentIntentListResponse list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String currency,
            @RequestParam(name = "created_from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant createdFrom,
            @RequestParam(name = "created_to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            Instant createdTo,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        MerchantId merchant = currentMerchant.require();
        PaymentIntents.Filter filter = new PaymentIntents.Filter(
                Optional.ofNullable(status).map(PaymentIntentsController::parseState),
                Optional.ofNullable(currency).map(PaymentIntentsController::parseCurrency),
                Optional.ofNullable(createdFrom),
                Optional.ofNullable(createdTo),
                Optional.ofNullable(q).filter(text -> !text.isBlank()));
        Page<PaymentIntent> page = listQuery.list(merchant, filter,
                cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return new PaymentIntentListResponse(page.items().stream().map(PaymentIntentResponse::from).toList(),
                page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/payment_intents/{id}}; another merchant's intent is a 404. */
    @GetMapping("/{id}")
    public PaymentIntentResponse get(@PathVariable String id) {
        return PaymentIntentResponse.from(intents.require(currentMerchant.require(), id));
    }

    /** {@code POST /v1/payment_intents/{id}/cancel}; the body is optional. */
    @PostMapping("/{id}/cancel")
    public PaymentIntentResponse cancel(@PathVariable String id,
            @Valid @RequestBody(required = false) CancelPaymentIntentRequest request) {
        MerchantId merchant = currentMerchant.require();
        return PaymentIntentResponse.from(intents.cancel(merchant, id, request == null ? null : request.reason()));
    }

    /**
     * {@code POST /v1/payment_intents/{id}/confirm} (FR-1.11, FR-1.12). Managed idempotency, the
     * two-transaction flow: tx1 records {@code processing} and the attempt, the charge runs outside
     * any transaction, and tx2 records the outcome, posts the capture entry, moves the intent and
     * stores the byte-exact response.
     */
    @IdempotencyManaged
    @PostMapping("/{id}/confirm")
    public ResponseEntity<byte[]> confirm(@PathVariable String id,
            @Valid @RequestBody ConfirmPaymentIntentRequest request) {
        MerchantId merchant = currentMerchant.require();
        PaymentConfirmations.ConfirmCommand command = new PaymentConfirmations.ConfirmCommand(
                request.paymentMethod(), request.cardExpMonth(), request.cardExpYear(), request.cardCvc());
        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant, id, command);
        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        return ledgers.inRetryingTransaction(() -> {
            PaymentIntent finished = confirmations.finish(attempt, call);
            byte[] body = responses.render("PaymentIntent", PaymentIntentResponse.from(finished),
                    currentMerchant.apiVersion());
            return idempotencyContext.complete(ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body));
        });
    }

    /** {@code GET /v1/payment_intents/{id}/timeline}; oldest first, cursor-paged. */
    @GetMapping("/{id}/timeline")
    public PaymentIntentTimelineResponse getTimeline(@PathVariable String id,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        MerchantId merchant = currentMerchant.require();
        PaymentTimeline.Timeline page = timeline.timeline(merchant, id,
                cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return PaymentIntentTimelineResponse.from(id, page);
    }

    private static PiState parseState(String status) {
        return PiState.fromWire(status)
                .orElseThrow(() -> new IllegalArgumentException("unknown payment intent state: " + status));
    }

    /**
     * Query values are parsed by hand: an unconvertible enum bound straight to {@code CurrencyCode}
     * fails the type conversion and reaches the generic handler as a 500, while an invalid filter is
     * a client error the contract documents as 400.
     */
    private static CurrencyCode parseCurrency(String currency) {
        try {
            return CurrencyCode.valueOf(currency);
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException("unknown currency: " + currency);
        }
    }

    /** The contract's {@code CreatePaymentIntentRequest}. */
    public record CreatePaymentIntentRequest(@NotNull @Min(1) Long amountMinor, @NotNull CurrencyCode currency,
            @Size(max = 500) String description,
            Map<String, String> metadata) {
    }

    /** The contract's {@code CancelPaymentIntentRequest}. */
    public record CancelPaymentIntentRequest(@Size(max = 500) String reason) {
    }

    /** The contract's {@code ConfirmPaymentIntentRequest}. */
    public record ConfirmPaymentIntentRequest(@NotBlank String paymentMethod,
            @Min(1) @Max(12) Integer cardExpMonth, Integer cardExpYear,
            @Pattern(regexp = "\\d{3,4}") String cardCvc) {
    }

    /**
     * The contract's {@code PaymentIntentList}. The schema declares {@code next_cursor} as a plain
     * string (unlike the refund and timeline lists, which declare it nullable), so on the last page
     * the field is omitted rather than sent as null.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record PaymentIntentListResponse(List<PaymentIntentResponse> data, String nextCursor) {
    }
}
