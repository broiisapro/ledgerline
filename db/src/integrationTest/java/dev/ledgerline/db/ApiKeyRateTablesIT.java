package dev.ledgerline.db;

import static dev.ledgerline.db.PostgresSupport.assertRefused;
import static dev.ledgerline.db.PostgresSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A key's own request limit, and the one bucket all instances of the API share for it. */
class ApiKeyRateTablesIT {

    private static final String LIMIT = "UPDATE api_keys SET rate_limit_per_second = ? WHERE id = ?";
    private static final String BUCKET = """
            INSERT INTO api_key_rate_buckets (key_id, tokens_micro, refilled_at, leases)
            VALUES (?, ?, now(), ?::jsonb)
            """;

    @Test
    void aKeyHasNoLimitOfItsOwnUntilOneIsSet() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            String key = apiKey(connection);

            assertEquals(1, execute(connection,
                    "UPDATE api_keys SET name = name WHERE id = ? AND rate_limit_per_second IS NULL", key));
            assertEquals(1, execute(connection, LIMIT, 10_000, key));
            assertEquals(1, execute(connection, LIMIT, null, key));

            assertRefused("23514", connection, LIMIT, 0, key);
            assertRefused("23514", connection, LIMIT, -5, key);
            assertRefused("23514", connection, LIMIT, 1_000_001, key);
        }
    }

    @Test
    void aKeyHasOneBucketThatIsNeverOverdrawn() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            String key = apiKey(connection);

            assertEquals(1, execute(connection, BUCKET, key, 200_000_000L, "{}"));

            assertRefused("23505", connection, BUCKET, key, 200_000_000L, "{}");
            assertRefused("23514", connection, BUCKET, apiKey(connection), -1L, "{}");
            assertRefused("23514", connection, BUCKET, apiKey(connection), 0L, "[]");
            assertRefused("23503", connection, BUCKET, "key_unknown", 0L, "{}");
        }
    }

    @Test
    void theApplicationCannotRemoveABucket() throws Exception {
        assertEquals(List.of("INSERT", "SELECT", "UPDATE"), PostgresSupport.appPrivileges("api_key_rate_buckets"));
    }

    private static String apiKey(Connection connection) throws SQLException {
        String id = PostgresSupport.id("key");
        execute(connection, "INSERT INTO api_keys (id, merchant_id, key_hash, display_prefix) "
                + "VALUES (?, ?, decode(md5(?), 'hex'), 'sk_test_abcd')", id, PostgresSupport.merchant(connection), id);
        return id;
    }
}
