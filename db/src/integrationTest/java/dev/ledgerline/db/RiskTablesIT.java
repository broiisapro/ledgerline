package dev.ledgerline.db;

import static dev.ledgerline.db.PostgresSupport.assertRefused;
import static dev.ledgerline.db.PostgresSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Stored risk decisions and the labels of simulated traffic: written once, never changed. */
class RiskTablesIT {

    private static final String FINGERPRINT = "0123456789abcdef";
    private static final String DECISION = """
            INSERT INTO risk_decisions (id, merchant_id, intent_id, action, score, reasons, rules_version,
                                        amount_minor, currency, card_fingerprint, card_country, ip_country, decided_at)
            VALUES (?, ?, ?, ?, ?, '[]', '2026-11-01', 2500, 'CAD', ?, 'CA', 'US', now())
            """;
    private static final String LABEL = "INSERT INTO risk_labels (intent_id, label, created_at) VALUES (?, ?, now())";

    @Test
    void aPaymentCanBeJudgedMoreThanOnceAndEveryDecisionIsComplete() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            String merchant = PostgresSupport.merchant(connection);
            String intent = PostgresSupport.paymentIntent(connection, merchant);

            assertEquals(1, execute(connection, DECISION, id(), merchant, intent, "REVIEW", 50, FINGERPRINT));
            assertEquals(1, execute(connection, DECISION, id(), merchant, intent, "ALLOW", 0, FINGERPRINT));

            assertRefused("23514", connection, DECISION, id(), merchant, intent, "MAYBE", 50, FINGERPRINT);
            assertRefused("23514", connection, DECISION, id(), merchant, intent, "BLOCK", -1, FINGERPRINT);
            assertRefused("23514", connection, DECISION, id(), merchant, intent, "BLOCK", 100, "pm_card_visa");
            assertRefused("23503", connection, DECISION, id(), merchant, "pi_unknown", "ALLOW", 0, FINGERPRINT);
        }
    }

    @Test
    void aPaymentHasOneLabel() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            String intent = PostgresSupport.paymentIntent(connection, PostgresSupport.merchant(connection));

            assertRefused("23514", connection, LABEL, intent, "suspicious");
            assertEquals(1, execute(connection, LABEL, intent, "card_testing"));
            assertRefused("23505", connection, LABEL, intent, "normal");
        }
    }

    @Test
    void theApplicationRoleCanAddAndReadButNeverChange() throws Exception {
        assertEquals(List.of("INSERT", "SELECT"), PostgresSupport.appPrivileges("risk_decisions"));
        assertEquals(List.of("INSERT", "SELECT"), PostgresSupport.appPrivileges("risk_labels"));
    }

    private static String id() {
        return PostgresSupport.id("rd");
    }
}
