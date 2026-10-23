package dev.ledgerline.api.web.payments;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.idempotency.IdempotencyContext;
import dev.ledgerline.api.idempotency.IdempotencyManaged;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.Refund;
import dev.ledgerline.api.payments.Refunds;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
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

/**
 * Refunds (FR-1.15). Creation is {@link IdempotencyManaged} like the confirm flow: the handler
 * owns the two transactions around the processor call, renders the 201 response at the request's
 * version and completes the idempotency record inside the final transaction, so the PENDING refund
 * entry, the intent transition, the {@code refund.succeeded} event and the stored response commit
 * together. The {@code refund.created} event commits with the row in the first transaction.
 */
@RestController
@RequestMapping("/v1/refunds")
public class RefundsController {

    private final Refunds refunds;
    private final MerchantLedgers ledgers;
    private final IdempotencyContext idempotencyContext;
    private final PaymentResponseRenderer responses;
    private final CurrentMerchant currentMerchant;

    public RefundsController(Refunds refunds, MerchantLedgers ledgers, IdempotencyContext idempotencyContext,
            PaymentResponseRenderer responses, CurrentMerchant currentMerchant) {
        this.refunds = refunds;
        this.ledgers = ledgers;
        this.idempotencyContext = idempotencyContext;
        this.responses = responses;
        this.currentMerchant = currentMerchant;
    }

    /**
     * {@code POST /v1/refunds}: the full remaining amount by default or a partial amount. The
     * cumulative refunded amount can never exceed the captured amount (enforced under the intent's
     * version, so concurrent refunds cannot exceed it), and the merchant's available balance must
     * cover the amount.
     */
    @IdempotencyManaged
    @PostMapping
    public ResponseEntity<byte[]> create(@Valid @RequestBody CreateRefundRequest request) {
        MerchantId merchant = currentMerchant.require();
        Refunds.RefundPreparation preparation = refunds.prepare(merchant, request.paymentIntent(),
                request.amountMinor(), request.reason());
        Refunds.RefundCall call = refunds.submit(preparation);
        return ledgers.inRetryingTransaction(() -> {
            Refund refund = refunds.finish(preparation, call);
            byte[] body = responses.render("Refund", RefundResponse.from(refund), currentMerchant.apiVersion());
            return idempotencyContext.complete(ResponseEntity.status(HttpStatus.CREATED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body));
        });
    }

    /** {@code GET /v1/refunds}; newest first, cursor-paged, filtered by intent and status. */
    @GetMapping
    public RefundListResponse list(@RequestParam(name = "payment_intent", required = false) String paymentIntent,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        MerchantId merchant = currentMerchant.require();
        Page<Refund> page = refunds.list(merchant, Optional.ofNullable(paymentIntent),
                Optional.ofNullable(status), cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return new RefundListResponse(page.items().stream().map(RefundResponse::from).toList(),
                page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/refunds/{id}}; another merchant's refund is a 404. */
    @GetMapping("/{id}")
    public RefundResponse get(@PathVariable String id) {
        return RefundResponse.from(refunds.require(currentMerchant.require(), id));
    }

    /** The contract's {@code CreateRefundRequest}. */
    public record CreateRefundRequest(@NotBlank String paymentIntent, @Min(1) Long amountMinor, String reason) {
    }

    /** The contract's {@code RefundList}; {@code next_cursor} is nullable in the schema. */
    public record RefundListResponse(List<RefundResponse> data, String nextCursor) {
    }
}
