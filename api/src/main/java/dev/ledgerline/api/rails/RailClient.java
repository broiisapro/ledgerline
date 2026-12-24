package dev.ledgerline.api.rails;

import dev.ledgerline.api.processor.ProcessorClient.SettlementFile;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

/**
 * The port to the simulated Canadian bank rail that carries money requests. It sits next to
 * {@link dev.ledgerline.api.processor.ProcessorClient} and follows the same rules: every call runs
 * outside a database transaction, creating carries the caller's deterministic idempotency key, and
 * an {@code Unknown} answer is settled by looking the request up, never by using a new key.
 */
public interface RailClient {

    /** Sends the request to the payer. Repeating it with the same key is safe. */
    CreateOutcome create(RailRequest request, String idempotencyKey);

    /**
     * Where the request stands now, or empty if the rail has never seen the key.
     *
     * @throws RailClientException when the rail could not be asked
     */
    Optional<RailStatus> lookup(String idempotencyKey);

    /**
     * Withdraws the request. {@code Closed} means it had already ended another way, for example
     * because the payer accepted first, and carries that final status.
     */
    CancelOutcome cancel(String railRef);

    /**
     * The rail's settlement file for one UTC business date.
     *
     * @throws RailClientException when the file could not be fetched or read
     */
    SettlementFile settlement(LocalDate businessDateUtc);

    record RailRequest(String moneyRequestId, String merchantId, String payerHandle, long amountMinor,
                       CurrencyCode currency, String memo, Instant expiresAt) {
    }

    enum State {
        REQUESTED,
        ACCEPTED,
        DECLINED,
        EXPIRED,
        CANCELLED
    }

    /**
     * @param declineCode why it was declined, else null
     * @param resolvedAt when it reached its final state, null while it is {@code REQUESTED}
     */
    record RailStatus(String railRef, State state, String declineCode, Instant resolvedAt) {
    }

    sealed interface CreateOutcome {

        /** The rail has the request; on a replay it may already be past {@code REQUESTED}. */
        record Recorded(RailStatus status) implements CreateOutcome {
        }

        /** The rail refused the request itself, so there is nothing to look up. */
        record Rejected(String code) implements CreateOutcome {
        }

        record Unknown(String errorClass) implements CreateOutcome {
        }
    }

    sealed interface CancelOutcome {

        record Cancelled(RailStatus status) implements CancelOutcome {
        }

        record Closed(RailStatus status) implements CancelOutcome {
        }

        /** The rail has no request with this reference. */
        record NotFound() implements CancelOutcome {
        }

        record Unknown(String errorClass) implements CancelOutcome {
        }
    }
}
