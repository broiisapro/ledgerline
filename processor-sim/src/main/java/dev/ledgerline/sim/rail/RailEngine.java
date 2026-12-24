package dev.ledgerline.sim.rail;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.ProcessorEngine.Delivery;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/**
 * The simulated Canadian bank rail for requesting money: a merchant asks a payer for an amount, and
 * the payer accepts, declines or lets the request expire. A plain library with no Spring in it, like
 * {@link dev.ledgerline.sim.ProcessorEngine}, so it runs inside the API or behind
 * {@code /sim/v1/rail}.
 *
 * <p>Creating a request is idempotent on the caller's key, and every draw is derived from the seed
 * and that key, so the same seed and the same calls always give the same outcomes. Time comes from
 * the injected {@link java.time.Clock}: a request expires when the clock reaches its
 * {@code expiresAt}, without anything having to run at that moment.
 *
 * <p>Injected timeouts and server errors are about the response, never about the operation: the
 * request is recorded, the first answer carries a {@link Delivery} marker, and a lookup or a replay
 * returns what was recorded.
 */
public interface RailEngine {

    /** Where a request stands. Everything except {@code REQUESTED} is final. */
    enum Status {
        REQUESTED,
        ACCEPTED,
        DECLINED,
        EXPIRED,
        CANCELLED
    }

    /** An instruction to ask {@code payerHandle} for money. */
    record CreateRequest(String idempotencyKey, String payerHandle, long amountMinor, CurrencyCode currency,
                         String memo, Instant expiresAt, String objectId, String merchantRef) {

        public CreateRequest {
            requireText(idempotencyKey, "idempotencyKey");
            requireText(payerHandle, "payerHandle");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    /**
     * A request the rail has seen, as of the moment it was read.
     *
     * @param declineCode why it was declined, else null
     * @param resolvedAt when it reached its final status, else null; for an expired request this is
     *     {@code expiresAt}, however late it is read
     */
    record MoneyRequest(String railRef, String idempotencyKey, String objectId, String merchantRef,
                        String payerHandle, long amountMinor, CurrencyCode currency, String memo, Status status,
                        String declineCode, Instant createdAt, Instant expiresAt, Instant resolvedAt) {
    }

    /**
     * The rail's answer to a call.
     *
     * @param applied whether the request is in the state the call asked for; false when the request
     *     had already reached another final status, which {@code request} shows
     * @param delivery whether the caller actually received this answer
     */
    record Result(MoneyRequest request, boolean applied, Delivery delivery) {

        public Result {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(delivery, "delivery");
        }
    }

    /** Why a request was declined. */
    final class Codes {

        public static final String PAYER_DECLINED = "payer_declined";
        public static final String INSUFFICIENT_FUNDS = "insufficient_funds";
        public static final String PAYER_BANK_REJECTED = "payer_bank_rejected";

        private Codes() {
        }
    }

    /** The {@code record_type} values of the rail settlement file. */
    final class RecordTypes {

        /** An accepted money request: a positive amount credited to the merchant. */
        public static final String MONEY_REQUEST = "MONEY_REQUEST";

        private RecordTypes() {
        }
    }

    /**
     * Records a request and sends it to the payer. The rail carries Canadian dollars only and the
     * amount must be positive; anything else is a caller error and throws. A request whose
     * {@code expiresAt} has already passed is recorded and is expired from the start, so a caller
     * that retries late still gets a final answer.
     */
    Result create(CreateRequest request);

    /**
     * The payer accepts. With a configured decline probability the payer's bank may refuse to pay,
     * which leaves the request {@code DECLINED}: that is still the outcome of accepting.
     */
    Optional<Result> accept(String railRef);

    /** The payer declines. */
    Optional<Result> decline(String railRef);

    /** The merchant withdraws the request. */
    Optional<Result> cancel(String railRef);

    Optional<MoneyRequest> byRef(String railRef);

    Optional<MoneyRequest> byIdempotencyKey(String idempotencyKey);

    /**
     * The rail's settlement file for one UTC business date, in the same CSV layout as the card
     * file. Only accepted requests settle, on the date they were accepted. The configured
     * settlement corruption applies, and the same seed and inputs give identical bytes.
     */
    String settlementCsv(LocalDate businessDateUtc);

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be present");
        }
    }
}
