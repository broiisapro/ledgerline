package dev.ledgerline.api.processor.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.ConcurrencyRetryPolicy;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient.EventPage;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** What happens to a page of processor events when applying it fails. */
class ProcessorEventConsumerTest {

    private static final Instant NOW = Instant.parse("2026-12-24T07:00:00Z");
    private static final int MAX_ATTEMPTS = 3;

    /** Everything that happened, in order. */
    private final List<String> steps = new ArrayList<>();
    private final List<RuntimeException> failures = new ArrayList<>();

    @Test
    void aPageThatLosesARaceIsAppliedAgainAsAWholeInANewTransaction() {
        failures.add(postgres("40001"));
        failures.add(postgres("40P01"));

        assertThat(consumer().pollOnce()).isEqualTo(2);

        assertThat(steps).containsExactly(
                "begin", "evt_1", "evt_2 fails", "rollback",
                "begin", "evt_1", "evt_2 fails", "rollback",
                "begin", "evt_1", "evt_2", "cursor", "commit");
    }

    @Test
    void aPageThatKeepsLosingIsLeftForTheNextPollWithTheCursorWhereItWas() {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            failures.add(postgres("40001"));
        }

        assertThatThrownBy(() -> consumer().pollOnce()).isInstanceOf(ConcurrencyConflictException.class);

        assertThat(steps).doesNotContain("cursor", "commit").filteredOn("begin"::equals).hasSize(MAX_ATTEMPTS);
    }

    @Test
    void anyOtherFailureIsNotRetried() {
        RuntimeException broken = postgres("23514");
        failures.add(broken);

        assertThatThrownBy(() -> consumer().pollOnce()).isSameAs(broken);

        assertThat(steps).containsExactly("begin", "evt_1", "evt_2 fails", "rollback");
    }

    private ProcessorEventConsumer consumer() {
        ConcurrencyRetryPolicy retryPolicy = new ConcurrencyRetryPolicy(0, 0, MAX_ATTEMPTS, millis -> { },
                new SimpleMeterRegistry());
        return new ProcessorEventConsumer(feed(), database(), new TransactionHelper(transactions()), retryPolicy,
                List.of(new FailingListener()), Clock.fixed(NOW, ZoneOffset.UTC), 100, 10);
    }

    /** Fails on the second event of the page for as long as {@link #failures} has any. */
    private final class FailingListener implements ProcessorEventListener {

        @Override
        public Set<String> eventTypes() {
            return Set.of("payout.paid");
        }

        @Override
        public void apply(ProcessorEvent event) {
            if (event.id().equals("evt_2") && !failures.isEmpty()) {
                steps.add(event.id() + " fails");
                throw failures.removeFirst();
            }
            steps.add(event.id());
        }
    }

    private static RuntimeException postgres(String sqlState) {
        return new DataAccessException("could not apply", new SQLException("could not apply", sqlState));
    }

    private static ProcessorClient feed() {
        EventPage page = new EventPage(List.of(new ProcessorEvent("evt_1", "payout.paid", NOW, Map.of()),
                new ProcessorEvent("evt_2", "payout.paid", NOW, Map.of())), "evt_2");
        return (ProcessorClient) Proxy.newProxyInstance(ProcessorClient.class.getClassLoader(),
                new Class<?>[] {ProcessorClient.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("events")) {
                        return page;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /** No stored cursor to read; the only write is the cursor's. */
    private DSLContext database() {
        return DSL.using(new MockConnection(statement -> {
            if (statement.sql().startsWith("select")) {
                return new MockResult[] {new MockResult(0, DSL.using(SQLDialect.POSTGRES)
                        .newResult(dev.ledgerline.db.jooq.Tables.WORKER_CURSORS.CURSOR))};
            }
            steps.add("cursor");
            return new MockResult[] {new MockResult(1)};
        }), SQLDialect.POSTGRES);
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
                steps.add("begin");
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                steps.add("commit");
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) {
                steps.add("rollback");
            }
        });
    }
}
