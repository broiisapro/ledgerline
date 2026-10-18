package dev.ledgerline.api.web.payouts;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.idempotency.IdempotencyContext;
import dev.ledgerline.api.idempotency.IdempotencyManaged;
import dev.ledgerline.api.payouts.Payout;
import dev.ledgerline.api.payouts.PayoutStatus;
import dev.ledgerline.api.payouts.Payouts;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/**
 * The payouts surface (FR-1.16): {@code POST} starts a payout run for one currency, {@code GET}
 * lists and reads them.
 *
 * <p>The POST is {@link IdempotencyManaged} (decision K12): creating the payout, holding its funds
 * and inserting its row is one transaction, the bank rail call runs outside every transaction, and
 * the final transaction applies the rail's answer and stores the rendered response — so the effect
 * and the replayable response commit together.
 */
@RestController
@RequestMapping("/v1/payouts")
public class PayoutController {

    private final Payouts payouts;
    private final IdempotencyContext idempotency;
    private final CurrentMerchant currentMerchant;
    private final ObjectMapper json;

    public PayoutController(Payouts payouts, IdempotencyContext idempotency, CurrentMerchant currentMerchant,
            ObjectMapper json) {
        this.payouts = payouts;
        this.idempotency = idempotency;
        this.currentMerchant = currentMerchant;
        this.json = json;
    }

    /** {@code POST /v1/payouts}; 201 with the payout in {@code in_transit}. */
    @PostMapping
    @IdempotencyManaged
    public ResponseEntity<byte[]> create(@Valid @RequestBody CreatePayoutRequest request) {
        MerchantId merchant = currentMerchant.require();
        Payout payout = payouts.create(merchant, request.currency(), request.amountMinor());
        return payouts.submit(payout, submitted -> {
            // the response is rendered here, with the application's mapper (snake_case, Java time),
            // because the stored bytes are what a replay returns; IdempotencyContext stores them as-is
            byte[] body = json.writeValueAsBytes(PayoutResponse.from(submitted));
            return idempotency.complete(ResponseEntity.status(HttpStatus.CREATED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body));
        });
    }

    /** {@code GET /v1/payouts}; newest first, cursor-paged, filtered by status and currency. */
    @GetMapping
    public PayoutListResponse list(@RequestParam(required = false) String status,
            @RequestParam(required = false) CurrencyCode currency,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        MerchantId merchant = currentMerchant.require();
        Page<Payout> page = payouts.list(merchant,
                Optional.ofNullable(status).map(PayoutController::status),
                Optional.ofNullable(currency),
                cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return new PayoutListResponse(page.items().stream().map(PayoutResponse::from).toList(),
                page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/payouts/{id}}; another merchant's payout is a 404 (FR-1.22). */
    @GetMapping("/{id}")
    public PayoutResponse get(@PathVariable String id) {
        return payouts.find(currentMerchant.require(), id)
                .map(PayoutResponse::from)
                .orElseThrow(() -> new NotFoundException("No payout " + id + " for this merchant."));
    }

    private static PayoutStatus status(String value) {
        return PayoutStatus.fromWire(value)
                .orElseThrow(() -> new IllegalArgumentException("status must be one of pending, in_transit, "
                        + "paid, failed"));
    }

    /** The contract's {@code CreatePayoutRequest}; {@code amount_minor} omitted means the whole balance. */
    public record CreatePayoutRequest(@NotNull CurrencyCode currency, @Min(1) Long amountMinor) {
    }

    /** The contract's {@code PayoutList}; {@code next_cursor} is null on the last page. */
    public record PayoutListResponse(List<PayoutResponse> data, String nextCursor) {
    }
}
