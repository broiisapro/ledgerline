package dev.ledgerline.api.rails;

import dev.ledgerline.api.rails.RailClient.CancelOutcome;
import dev.ledgerline.api.rails.RailClient.CreateOutcome;
import dev.ledgerline.api.rails.RailClient.RailRequest;
import dev.ledgerline.api.rails.RailClient.RailStatus;
import dev.ledgerline.api.rails.RailClient.State;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Keeps money requests and the bank rail in step. The rail decides how a request ends; this class
 * asks it and has {@link MoneyRequests} apply the answer. Every call runs outside a transaction.
 *
 * <p>A lost answer needs no special care: the request stays open here, and the next
 * {@link #followUp} looks it up. If the rail doesn't know it, because the first call never got
 * there, it is sent again with the same key.
 */
@Component
public class MoneyRequestRail {

    private static final Logger LOG = LoggerFactory.getLogger(MoneyRequestRail.class);

    private final RailClient rail;
    private final MoneyRequests requests;
    private final Clock clock;
    private final int batchSize;

    /** Where the next pass goes on, so that every open request gets its turn. */
    private Optional<MoneyRequest> last = Optional.empty();

    public MoneyRequestRail(RailClient rail, MoneyRequests requests, Clock clock,
            @Value("${ledgerline.rail.worker.batch-size:50}") int batchSize) {
        this.rail = Objects.requireNonNull(rail, "rail");
        this.requests = Objects.requireNonNull(requests, "requests");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.batchSize = batchSize;
    }

    /** Sends a stored request right away. A failure is only logged, because the next pass sends it again. */
    public void send(MoneyRequest request) {
        try {
            place(request).ifPresent(answer -> requests.applyNow(request.id(), answer));
        } catch (RuntimeException failure) {
            LOG.warn("money request {} did not get through to the rail; the next pass tries again", request.id(),
                    failure);
        }
    }

    /**
     * Withdraws the request on the rail and returns how it stands there: cancelled, or ended another
     * way first. The caller applies the answer.
     *
     * @throws MoneyRequestException when the rail doesn't say
     */
    public RailStatus withdraw(MoneyRequest request) {
        try {
            // looking it up first covers a request the rail hasn't seen, or whose answer was lost
            RailStatus standing = rail.lookup(request.railKey()).or(() -> place(request))
                    .orElseThrow(() -> MoneyRequestException.railUnavailable(null));
            if (standing.state() != State.REQUESTED) {
                return standing;
            }
            return switch (rail.cancel(standing.railRef())) {
                case CancelOutcome.Cancelled cancelled -> cancelled.status();
                case CancelOutcome.Closed closed -> closed.status();
                // the rail may have cancelled it all the same
                case CancelOutcome.Unknown _, CancelOutcome.NotFound _ -> rail.lookup(request.railKey())
                        .filter(now -> now.state() != State.REQUESTED)
                        .orElseThrow(() -> MoneyRequestException.railUnavailable(null));
            };
        } catch (RailClientException unreachable) {
            throw MoneyRequestException.railUnavailable(unreachable);
        }
    }

    /**
     * One pass over the next open requests: asks the rail about each and applies the answer. One
     * request that fails doesn't stop the others, but a rail that can't be reached ends the pass.
     *
     * @return how many reached a final status
     */
    public synchronized int followUp() {
        List<MoneyRequest> batch = requests.open(last, batchSize);
        int resolved = 0;
        for (MoneyRequest request : batch) {
            // moved first, so the next pass starts after a request that always fails
            last = Optional.of(request);
            try {
                Optional<RailStatus> answer = rail.lookup(request.railKey()).or(() -> place(request));
                if (answer.filter(standing -> isNews(request, standing))
                        .map(standing -> requests.applyNow(request.id(), standing).status().terminal())
                        .orElse(false)) {
                    resolved++;
                }
            } catch (RailClientException unreachable) {
                LOG.warn("the rail could not be asked about open money requests; the next pass tries again",
                        unreachable);
                return resolved;
            } catch (RuntimeException failure) {
                LOG.warn("money request {} could not be followed up; a later pass tries again", request.id(),
                        failure);
            }
        }
        if (batch.size() < batchSize) {
            last = Optional.empty();
        }
        return resolved;
    }

    /**
     * Asks the rail about these requests now, skipping the ones that are already final.
     *
     * @throws RailClientException when the rail can't be reached
     */
    public void followUp(Collection<String> ids) {
        for (MoneyRequest request : requests.openAmong(ids)) {
            rail.lookup(request.railKey()).filter(standing -> isNews(request, standing))
                    .ifPresent(standing -> requests.applyNow(request.id(), standing));
        }
    }

    /** Most open requests are still open on the rail, and those need no transaction. */
    private static boolean isNews(MoneyRequest request, RailStatus standing) {
        return standing.state() != State.REQUESTED
                || !request.railRef().equals(Optional.ofNullable(standing.railRef()));
    }

    /** Sends the request, or sends it again. Empty if the answer was lost. */
    private Optional<RailStatus> place(MoneyRequest request) {
        CreateOutcome outcome = rail.create(new RailRequest(request.id(), request.merchantId().value(),
                request.payerHandle(), request.amountMinor(), request.currency(), request.memo().orElse(null),
                request.expiresAt()), request.railKey());
        return switch (outcome) {
            case CreateOutcome.Recorded recorded -> Optional.of(recorded.status());
            case CreateOutcome.Rejected rejected ->
                    Optional.of(new RailStatus(null, State.DECLINED, rejected.code(), clock.instant()));
            case CreateOutcome.Unknown _ -> Optional.empty();
        };
    }
}
