package dev.ledgerline.load;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class LoadFundingTest {

    private static final String HOLD_CONTRA = "acct_06gpxcfj21wkvdxd2brxzevjc0";
    private static final String MERCHANT_BALANCE = "acct_06gpxcfhxdy2de3g8d726kaxcc";

    @Test
    void findsTheMerchantBalanceLiabilityRatherThanTheFirstLiabilityInThePage() {
        String page = "{\"data\":["
                + "{\"id\":\"" + HOLD_CONTRA + "\",\"merchant_id\":\"mch_1\",\"type\":\"LIABILITY\","
                + "\"normal_side\":\"credit\",\"currency\":\"CAD\",\"name\":\"holds_contra\","
                + "\"overdraft_limit_minor\":0,\"metadata\":{}},"
                + "{\"id\":\"" + MERCHANT_BALANCE + "\",\"merchant_id\":\"mch_1\",\"type\":\"LIABILITY\","
                + "\"normal_side\":\"credit\",\"currency\":\"CAD\",\"name\":\"merchant_balance\","
                + "\"overdraft_limit_minor\":0,\"metadata\":{}}"
                + "],\"next_cursor\":null}";

        assertEquals(MERCHANT_BALANCE, LoadFunding.liabilityId(page, "merchant_balance").orElseThrow());
        assertTrue(LoadFunding.liabilityId(page, "does_not_exist").isEmpty());
    }

    @Test
    void chunksAllOneThousandAccountsIntoEntriesOfAtMostNinetyNinePlusTheLiability() {
        List<String> accounts = IntStream.range(0, 1_000)
                .mapToObj(index -> String.format("acct_%026d", index))
                .toList();

        List<List<String>> chunks = LoadFunding.chunks(accounts, LoadFunding.MAX_POSTINGS - 1);

        assertEquals(11, chunks.size());
        assertEquals(99, chunks.get(0).size());
        assertEquals(10, chunks.get(10).size());
        assertEquals(accounts, chunks.stream().flatMap(List::stream).toList());
        assertTrue(chunks.stream().allMatch(chunk -> chunk.size() <= LoadFunding.MAX_POSTINGS - 1));
    }

    @Test
    void anEmptyAccountListSplitsIntoNoEntriesAndIsRejectedByTheBodyBuilder() {
        assertTrue(LoadFunding.chunks(List.of(), 99).isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> LoadFunding.fundingEntryBody(List.of(), MERCHANT_BALANCE, 1_000L));
        assertThrows(IllegalArgumentException.class, () -> LoadFunding.chunks(List.of("acct_x"), 0));
    }

    @Test
    void theFundingEntryIsBalancedAndUsesTheOneOpenLegalShape() {
        List<String> accounts = List.of("acct_a", "acct_b", "acct_c");

        String body = LoadFunding.fundingEntryBody(accounts, MERCHANT_BALANCE, 5_000L);

        assertTrue(body.contains("\"type\":\"OPENING\""), body);
        assertTrue(body.contains("\"account_id\":\"acct_a\",\"amount_minor\":5000,\"currency\":\"CAD\","
                + "\"layer\":\"POSTED\""), body);
        assertTrue(body.contains("\"account_id\":\"" + MERCHANT_BALANCE
                + "\",\"amount_minor\":-15000,\"currency\":\"CAD\",\"layer\":\"POSTED\""), body);
        assertEquals(3, count(body, "\"amount_minor\":5000"));
        assertEquals(1, count(body, "\"amount_minor\":-15000"));
    }

    @Test
    void anOverflowingFundingEntryIsRejectedInsteadOfSilentlyWritingAWrongAmount() {
        List<String> accounts = new ArrayList<>();
        accounts.add("acct_a");
        accounts.add("acct_b");

        assertThrows(ArithmeticException.class,
                () -> LoadFunding.fundingEntryBody(accounts, MERCHANT_BALANCE, Long.MAX_VALUE));
    }

    @Test
    void theDefaultTopUpCoversAWholeProfileOfRandomWalkAndThenSome() {
        // The profile moves ~118k transfers of mean 5,000 minor units; the per-account walk's
        // deviation is tens of thousands, so 1e9 is three orders of magnitude of headroom.
        assertTrue(LoadFunding.DEFAULT_TOP_UP_MINOR >= 1_000_000_000L);
        assertFalse(LoadFunding.fundingEntryBody(List.of("acct_a"), MERCHANT_BALANCE,
                LoadFunding.DEFAULT_TOP_UP_MINOR).isEmpty());
    }

    private static int count(String text, String needle) {
        int count = 0;
        for (int index = text.indexOf(needle); index >= 0; index = text.indexOf(needle, index + 1)) {
            count++;
        }
        return count;
    }
}
