package dev.ledgerline.db;

import static dev.ledgerline.db.PostgresSupport.assertRefused;
import static dev.ledgerline.db.PostgresSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Money requests, and what reconciliation needs to settle them from the bank rail's own file. */
class RailsTablesIT {

    private static final String REQUESTED = """
            INSERT INTO money_requests (id, merchant_id, payer_handle, amount_minor, currency, expires_at,
                                        created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, now() + interval '1 day', now(), now())
            """;
    private static final String WITH_STATUS = """
            INSERT INTO money_requests (id, merchant_id, payer_handle, amount_minor, status, entry_id,
                                        posted_entry_id, resolved_at, expires_at, created_at, updated_at)
            VALUES (?, ?, 'payer@example.com', 2500, ?, ?, ?, CASE WHEN ? THEN now() END,
                    now() + interval '1 day', now(), now())
            """;
    private static final String RUN = "INSERT INTO recon_runs (id, settlement_date, run_type) VALUES (?, ?, ?)";
    private static final String RECORD = """
            INSERT INTO settlement_records (id, settlement_date, record_type, processor_ref, currency, gross_minor,
                                            processor_fee_minor, net_minor, occurred_at)
            VALUES (?, DATE '2026-11-02', ?, 'rail_1', 'CAD', 2500, 0, 2500, now())
            """;

    @Test
    void aMoneyRequestIsInCanadianDollarsForAPositiveAmount() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            String merchant = PostgresSupport.merchant(connection);

            assertEquals(1, execute(connection, REQUESTED, id(), merchant, "payer@example.com", 2_500L, "CAD"));

            assertRefused("23514", connection, REQUESTED, id(), merchant, "payer@example.com", 2_500L, "USD");
            assertRefused("23514", connection, REQUESTED, id(), merchant, "payer@example.com", 0L, "CAD");
            assertRefused("23514", connection, REQUESTED, id(), merchant, "", 2_500L, "CAD");
            assertRefused("23503", connection, REQUESTED, id(), "mch_unknown", "payer@example.com", 2_500L, "CAD");
        }
    }

    @Test
    void onlyAnAcceptedRequestHasALedgerEntryAndOnlyAnOpenOneIsUnresolved() throws Exception {
        String entry = PostgresSupport.balancedEntry();
        String posted = PostgresSupport.balancedEntry();
        try (Connection connection = PostgresSupport.asApp()) {
            String merchant = PostgresSupport.merchant(connection);

            assertEquals(1, execute(connection, WITH_STATUS, id(), merchant, "accepted", entry, posted, true));
            assertEquals(1, execute(connection, WITH_STATUS, id(), merchant, "expired", null, null, true));

            assertRefused("23514", connection, WITH_STATUS, id(), merchant, "accepted", null, null, true);
            assertRefused("23514", connection, WITH_STATUS, id(), merchant, "declined", entry, null, true);
            assertRefused("23514", connection, WITH_STATUS, id(), merchant, "declined", null, null, false);
            assertRefused("23514", connection, WITH_STATUS, id(), merchant, "requested", null, null, true);
            assertRefused("23514", connection, WITH_STATUS, id(), merchant, "cancelled", null, posted, true);
            assertRefused("23514", connection, WITH_STATUS, id(), merchant, "refused", null, null, true);
        }
    }

    @Test
    void aRunIsForCardsUnlessItSaysOtherwise() throws Exception {
        LocalDate date = LocalDate.of(2031, 1, 1);
        try (Connection connection = PostgresSupport.asApp()) {
            String run = PostgresSupport.id("rr");
            execute(connection, "INSERT INTO recon_runs (id, settlement_date) VALUES (?, ?)", run, date);

            assertEquals(1, execute(connection,
                    "UPDATE recon_runs SET status = status WHERE id = ? AND run_type = 'card'", run));
            assertRefused("23505", connection, RUN, PostgresSupport.id("rr"), date, "card");
            assertRefused("23514", connection, RUN, PostgresSupport.id("rr"), date.plusDays(1), "wire");
        }
    }

    @Test
    void aCardRunAndARailRunCanShareADateButEachOnlyOnce() throws Exception {
        LocalDate date = LocalDate.of(2031, 2, 1);
        try (Connection connection = PostgresSupport.asApp()) {
            assertEquals(1, execute(connection, RUN, PostgresSupport.id("rr"), date, "card"));
            assertEquals(1, execute(connection, RUN, PostgresSupport.id("rr"), date, "rail"));

            assertRefused("23505", connection, RUN, PostgresSupport.id("rr"), date, "card");
            assertRefused("23505", connection, RUN, PostgresSupport.id("rr"), date, "rail");
        }
    }

    @Test
    void aSettlementRecordCanBeAMoneyRequest() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            assertEquals(1, execute(connection, RECORD, PostgresSupport.id("sr"), "MONEY_REQUEST"));
            assertEquals(1, execute(connection, RECORD, PostgresSupport.id("sr"), "CHARGE"));

            assertRefused("23514", connection, RECORD, PostgresSupport.id("sr"), "WIRE");
        }
    }

    @Test
    void theApplicationRoleHasExactlyTheRightsItNeeds() throws Exception {
        assertEquals(List.of("INSERT", "SELECT", "UPDATE"), PostgresSupport.appPrivileges("money_requests"));
    }

    private static String id() {
        return PostgresSupport.id("mr");
    }
}
