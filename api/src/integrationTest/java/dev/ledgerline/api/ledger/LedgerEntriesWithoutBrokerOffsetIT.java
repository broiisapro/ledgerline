package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerEntries.MerchantEntry;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** The journal read that feeds the broker: the only one that isn't scoped to a merchant. */
class LedgerEntriesWithoutBrokerOffsetIT extends PostgresIT {

    @Autowired
    private LedgerEntries entries;
    @Autowired
    private MerchantLedgers ledgers;
    @Autowired
    private IdGenerator ids;
    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void everyOlderEntryIsOnTheBroker() {
        // the database is shared, and other tests leave entries behind
        jdbc.update("""
                insert into ledger_broker_offsets (entry_id, topic, partition_no, record_offset, relayed_at)
                select id, 'test', 0, 0, now() from journal_entries
                on conflict do nothing""");
    }

    @Test
    void returnsTheUnsentEntriesOfEveryMerchantInIdOrder() {
        MerchantId one = newMerchant();
        MerchantId two = newMerchant();
        List<MerchantEntry> posted = Stream.of(one, two, one)
                .map(merchant -> new MerchantEntry(merchant, post(merchant)))
                .sorted(Comparator.comparing(posting -> posting.entry().id().value()))
                .toList();
        jdbc.update("""
                insert into ledger_broker_offsets (entry_id, topic, partition_no, record_offset, relayed_at)
                values (?, 'test', 0, 0, now())""", posted.get(1).entry().id().value());

        assertEquals(List.of(posted.get(0), posted.get(2)), entries.withoutBrokerOffset(Optional.empty(), 10));
        assertEquals(List.of(posted.get(0)), entries.withoutBrokerOffset(Optional.empty(), 1));
        assertEquals(List.of(posted.get(2)),
                entries.withoutBrokerOffset(Optional.of(posted.get(0).entry().id()), 10));
        assertEquals(List.of(), entries.withoutBrokerOffset(Optional.of(posted.get(2).entry().id()), 10));
    }

    private MerchantId newMerchant() {
        MerchantId merchant = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", merchant.value(), "broker-offset-it");
        return merchant;
    }

    private JournalEntry post(MerchantId merchant) {
        LedgerService ledger = ledgers.forMerchant(merchant);
        AccountId debit = account(ledger, AccountType.ASSET);
        AccountId credit = account(ledger, AccountType.EQUITY);
        PostResult result = ledger.post(new EntryRequest(EntryType.OPENING, "opening", List.of(
                new PostingRequest(debit, 1_000, CurrencyCode.CAD, Layer.POSTED),
                new PostingRequest(credit, -1_000, CurrencyCode.CAD, Layer.POSTED))));
        assertTrue(result instanceof PostResult.Posted, () -> "not posted: " + result);
        EntryId id = ((PostResult.Posted) result).entry().id();
        return entries.find(merchant, id).orElseThrow();
    }

    private AccountId account(LedgerService ledger, AccountType type) {
        String code = ids.next("code");
        return ledger.createAccount(new NewAccount(code, type, CurrencyCode.CAD, code)).id();
    }
}
