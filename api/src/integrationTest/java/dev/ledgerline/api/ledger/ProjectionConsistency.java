package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ledgerline.api.common.MerchantId;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The projection-consistency assertion shared by the ledger suites: every {@code account_balances}
 * row of a merchant must equal the sums recomputed from the raw postings, and the signed sum of all
 * accounts must be zero, which is the ledger's central invariant (FR-1.17, FR-1.25).
 *
 * <p>Later suites (property, race, contract) call {@link #assertMatches(JdbcTemplate, MerchantId)}
 * after their operations instead of re-writing the same SQL.
 */
public final class ProjectionConsistency {

    private ProjectionConsistency() {
    }

    /** Asserts projection equality and the zero-sum invariant for one merchant's accounts. */
    public static void assertMatches(JdbcTemplate jdbc, MerchantId merchant) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select b.account_id, b.posted, b.pending_delta, b.encumbered, "
                        + "coalesce(sum(case when p.layer = 'POSTED' then p.amount_minor end), 0) "
                        + "as recomputed_posted, "
                        + "coalesce(sum(case when p.layer = 'PENDING' then p.amount_minor end), 0) "
                        + "as recomputed_pending, "
                        + "coalesce(sum(case when p.layer = 'ENCUMBERED' then p.amount_minor end), 0) "
                        + "as recomputed_encumbered "
                        + "from account_balances b "
                        + "join accounts a on a.id = b.account_id "
                        + "left join postings p on p.account_id = b.account_id "
                        + "where a.merchant_id = ? "
                        + "group by b.account_id, b.posted, b.pending_delta, b.encumbered",
                merchant.value());

        long postedTotal = 0;
        for (Map<String, Object> row : rows) {
            String accountId = (String) row.get("account_id");
            assertEquals(((Number) row.get("posted")).longValue(), ((Number) row.get("recomputed_posted")).longValue(),
                    "posted projection for " + accountId);
            assertEquals(((Number) row.get("pending_delta")).longValue(),
                    ((Number) row.get("recomputed_pending")).longValue(), "pending projection for " + accountId);
            assertEquals(((Number) row.get("encumbered")).longValue(),
                    ((Number) row.get("recomputed_encumbered")).longValue(),
                    "encumbered projection for " + accountId);
            postedTotal += ((Number) row.get("posted")).longValue();
        }
        assertEquals(0L, postedTotal, "the signed sum of every account's posted balance is zero");
    }
}
