package dev.ledgerline.api.ledger;

import java.sql.SQLException;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;

/**
 * Reads PostgreSQL SQLSTATEs out of the exception chains jOOQ and Spring build around a failed
 * statement, without assuming which layer wrapped what: jOOQ throws
 * {@code org.jooq.exception.DataAccessException}, Spring's jOOQ support translates it to
 * {@code DataAccessException} subclasses, and either may carry the driver's {@link SQLException} at
 * a different depth.
 */
final class SqlStates {

    /** Serialization failure: the transaction must be retried. */
    static final String SERIALIZATION_FAILURE = "40001";
    /** Deadlock detected: the transaction must be retried. */
    static final String DEADLOCK_DETECTED = "40P01";
    /** Unique violation. */
    static final String UNIQUE_VIOLATION = "23505";

    private SqlStates() {
    }

    /** The first SQLSTATE found while walking the cause chain, when there is one. */
    static Optional<String> sqlStateOf(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sqlException && sqlException.getSQLState() != null) {
                return Optional.of(sqlException.getSQLState());
            }
        }
        return Optional.empty();
    }

    static String sqlStateOfOrUnknown(Throwable failure) {
        return sqlStateOf(failure).orElse("unknown");
    }

    /** A duplicate key, whether the state is readable or Spring already classified it. */
    static boolean isUniqueViolation(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
        }
        return sqlStateOf(failure).filter(UNIQUE_VIOLATION::equals).isPresent();
    }
}
