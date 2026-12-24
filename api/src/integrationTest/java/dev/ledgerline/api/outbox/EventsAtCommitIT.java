package dev.ledgerline.api.outbox;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;

class EventsAtCommitIT extends PostgresIT {

    @Autowired
    private EventsAtCommit atCommit;
    @Autowired
    private TransactionHelper transactions;
    @Autowired
    private DSLContext dsl;
    @Autowired
    private IdGenerator ids;
    @Autowired
    private Clock clock;
    @Autowired
    private JdbcTemplate jdbc;

    private MerchantId merchant;

    @BeforeEach
    void newMerchant() {
        merchant = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", merchant.value(), "at-commit-it");
    }

    @Test
    void severalChangesGiveOneEventWithTheLastState() {
        String one = ids.next("po");
        String other = ids.next("po");
        AtomicInteger state = new AtomicInteger();

        transactions.inTransaction(() -> {
            state.set(1);
            atCommit.publish(one, () -> event(one, state.get()));
            atCommit.publish(other, () -> event(other, state.get()));
            state.set(2);
            atCommit.publish(one, () -> event(one, state.get()));
            state.set(3);
        });

        assertEquals(List.of("{\"state\": 3}"), objects(one));
        assertEquals(List.of("{\"state\": 3}"), objects(other));
    }

    @Test
    void everyTransactionGivesItsOwnEvent() {
        String id = ids.next("po");

        for (int i = 1; i <= 2; i++) {
            int state = i;
            transactions.inTransaction(() -> atCommit.publish(id, () -> event(id, state)));
        }

        assertEquals(List.of("{\"state\": 1}", "{\"state\": 2}"), objects(id));
    }

    @Test
    void aRolledBackChangeGivesNone() {
        String id = ids.next("po");

        assertThrows(IllegalStateException.class, () -> transactions.inTransaction(() -> {
            atCommit.publish(id, () -> event(id, 1));
            throw new IllegalStateException("the change fails");
        }));

        assertEquals(List.of(), objects(id));
    }

    @Test
    void aChangeOutsideATransactionIsRefused() {
        String id = ids.next("po");

        assertThrows(IllegalTransactionStateException.class,
                () -> atCommit.publish(id, () -> event(id, 1)));
    }

    private DomainEvent event(String id, int state) {
        return new DomainEvent("payout.paid", "payout", id, merchant, Map.of("state", state), clock.instant());
    }

    private List<String> objects(String aggregateId) {
        return dsl.select(OUTBOX_EVENTS.API_OBJECT).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(aggregateId))
                .orderBy(OUTBOX_EVENTS.SEQ)
                .fetch(row -> row.value1().data());
    }
}
