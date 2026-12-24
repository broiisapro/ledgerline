package dev.ledgerline.api.streaming;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.IntSupplier;
import javax.sql.DataSource;

/**
 * Lets one instance relay at a time. Two at once would be correct but send most messages twice, so
 * the others skip their turn. The lock belongs to a database session, not to a transaction, and
 * PostgreSQL releases it when the session ends, for example because the instance died.
 */
final class RelayLock {

    private final DataSource dataSource;
    private final long key;

    /** @param key any fixed number that no other advisory lock uses */
    RelayLock(DataSource dataSource, long key) {
        this.dataSource = dataSource;
        this.key = key;
    }

    /** Runs {@code work}, or returns 0 when another instance holds the lock. */
    int whileNoOtherInstanceRelays(IntSupplier work) {
        try (Connection session = dataSource.getConnection(); Statement statement = session.createStatement()) {
            try (ResultSet locked = statement.executeQuery("SELECT pg_try_advisory_lock(" + key + ")")) {
                locked.next();
                if (!locked.getBoolean(1)) {
                    return 0;
                }
            }
            try {
                return work.getAsInt();
            } finally {
                statement.execute("SELECT pg_advisory_unlock(" + key + ")");
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("the broker relay's lock is unavailable", failure);
        }
    }
}
