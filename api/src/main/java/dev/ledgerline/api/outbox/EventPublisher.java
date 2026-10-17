package dev.ledgerline.api.outbox;

import dev.ledgerline.api.common.MerchantId;
import java.time.Instant;
import java.util.Map;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes an event to the transactional outbox (FR-1.19). Frozen for Phase 1.
 *
 * <p>Requires an active transaction: the outbox row commits with the business effect, so a rolled
 * back change leaves no event and a crash after commit loses none.
 */
public interface EventPublisher {

    @Transactional(propagation = Propagation.MANDATORY)
    void publish(DomainEvent event);
}
