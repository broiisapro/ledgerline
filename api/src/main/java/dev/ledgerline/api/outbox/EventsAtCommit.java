package dev.ledgerline.api.outbox;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Publishes the state something has when its transaction commits.
 *
 * <p>One transaction can change the same row several times. A reader that keeps a copy needs only
 * the last state, and a state in between was never visible to anyone. So however often a change is
 * announced, one event is built, right before the commit, and it commits with the change.
 */
@Component
public class EventsAtCommit {

    private final EventPublisher publisher;

    public EventsAtCommit(EventPublisher publisher) {
        this.publisher = publisher;
    }

    /**
     * Announces a change in the caller's transaction.
     *
     * @param id what has changed; one event per id and transaction
     * @param event builds the event, and must read the state itself
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(String id, Supplier<DomainEvent> event) {
        if (announced().add(id)) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    publisher.publish(event.get());
                }
            });
        }
    }

    /** The ids announced in this transaction. */
    @SuppressWarnings("unchecked")
    private Set<String> announced() {
        Set<String> ids = (Set<String>) TransactionSynchronizationManager.getResource(this);
        if (ids == null) {
            ids = new HashSet<>();
            TransactionSynchronizationManager.bindResource(this, ids);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    TransactionSynchronizationManager.unbindResourceIfPossible(EventsAtCommit.this);
                }
            });
        }
        return ids;
    }
}
