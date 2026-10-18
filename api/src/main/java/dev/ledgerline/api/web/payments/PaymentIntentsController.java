package dev.ledgerline.api.web.payments;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.payments.PaymentIntent;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PiState;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Payment intents (FR-1.10, FR-1.11): create, read, list and cancel. Every response is the canonical
 * (LATEST) object; the versioning advice renders it down to the request's version. Mutating requests
 * are wrapped by the idempotency filter in its default mode (there is no external call here), so
 * effect and stored response commit together.
 */
@RestController
@RequestMapping("/v1/payment_intents")
public class PaymentIntentsController {

    private final PaymentIntents intents;
    private final CurrentMerchant currentMerchant;

    public PaymentIntentsController(PaymentIntents intents, CurrentMerchant currentMerchant) {
        this.intents = intents;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/payment_intents}; 201 with the intent in {@code requires_payment_method}. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentIntentResponse create(@Valid @RequestBody CreatePaymentIntentRequest request) {
        MerchantId merchant = currentMerchant.require();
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
        Page<PaymentIntent> page = intents.list(merchant, filter,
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

    /**
     * The contract's {@code PaymentIntentList}. The schema declares {@code next_cursor} as a plain
     * string (unlike the refund and timeline lists, which declare it nullable), so on the last page
     * the field is omitted rather than sent as null.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record PaymentIntentListResponse(List<PaymentIntentResponse> data, String nextCursor) {
    }
}
