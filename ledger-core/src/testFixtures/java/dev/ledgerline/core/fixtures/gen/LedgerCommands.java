package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.FxMath;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.RejectionCode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import org.jetbrains.jetCheck.Generator;
import org.jetbrains.jetCheck.ImperativeCommand;
import org.jetbrains.jetCheck.IntDistribution;

/**
 * The jetCheck generators and imperative commands of the FR-1.25 stateful suite: random sequences
 * over create-account, balanced posts of 2 to 100 postings across layers, forced debits,
 * hold/release pairs, four-posting FX conversions, reversals (including repeated reversals),
 * and the deliberately faulty entries every rejection code covers.
 *
 * <p>Every choice a command makes is drawn through {@link ImperativeCommand.Environment}, so
 * jetCheck can shrink a failing sequence by removing commands and reducing generated values. The
 * commands never touch the environment outside the {@link LedgerSession} they were built with, and
 * the top-level scenario builds a fresh session per iteration, which is what makes shrinking sound.
 */
public final class LedgerCommands {

    /** How many commands one scenario runs; the average is 10, so a scenario is a small ledger. */
    public static final IntDistribution COMMANDS_PER_SCENARIO = IntDistribution.uniform(4, 16);

    private static final Generator<AccountType> ACCOUNT_TYPES = Generator.sampledFrom(AccountType.values());
    private static final Generator<CurrencyCode> CURRENCIES = weightedCurrencies();
    private static final Generator<Layer> LAYERS = Generator.sampledFrom(Layer.values());
    private static final Generator<Layer> TRANSFER_LAYERS = weightedLayers();
    private static final Generator<EntryType> BALANCED_TYPES = Generator.sampledFrom(
            EntryType.TRANSFER,
            EntryType.PAYMENT_CAPTURE,
            EntryType.SETTLEMENT,
            EntryType.OPENING);
    private static final Generator<EntryType> FORCED_TYPES = Generator.sampledFrom(
            EntryType.DISPUTE_DEBIT,
            EntryType.PROCESSOR_ADJUSTMENT);

    /** Small amounts keep the arithmetic far from overflow while still exercising splits. */
    private static final Generator<Long> SMALL_AMOUNTS = Generator.integers(1, 100_000).map(Integer::longValue);

    /** Three decades of amounts, biased small, large enough to matter but never near {@code long} overflow. */
    private static final Generator<Long> AMOUNTS = Generator.frequency(
            8, Generator.integers(1, 1_000).map(Integer::longValue),
            4, Generator.integers(1, 1_000_000).map(Integer::longValue),
            1, Generator.integers(1, 1_000_000_000).map(Integer::longValue));

    /** Overdraft limits: mostly zero, sometimes generous. */
    private static final Generator<Long> OVERDRAFT_LIMITS = Generator.frequency(
            6, Generator.constant(0L),
            3, Generator.integers(1, 100_000).map(Integer::longValue),
            1, Generator.integers(1, 1_000_000_000).map(Integer::longValue));

    /** Entry sizes: usually small, occasionally the 100-posting maximum. */
    private static final Generator<Integer> POSTING_COUNTS = Generator.frequency(
            10, Generator.integers(2, 8),
            4, Generator.integers(2, 20),
            1, Generator.integers(2, 100));

    private LedgerCommands() {
    }

    /**
     * The top-level command of one scenario: build the chart of accounts (every currency,
     * including JPY), then run a random command sequence, checking the invariants after every step.
     */
    public static ImperativeCommand scenario(Supplier<LedgerUnderTest> underTestFactory, LongConsumer operations) {
        return env -> {
            LedgerUnderTest underTest = underTestFactory.get();
            try {
                LedgerSession session = new LedgerSession(underTest.ledger(), operations);
                for (LedgerOp.CreateAccount account : env.generateValue(chartOfAccounts(), "chart of accounts")) {
                    session.executeAndCheck(account);
                }
                env.executeCommands(COMMANDS_PER_SCENARIO, commands(session));
            } finally {
                underTest.close();
            }
        };
    }

    static Generator<? extends ImperativeCommand> commands(LedgerSession session) {
        LinkedHashMap<Generator<? extends ImperativeCommand>, Integer> weighted = new LinkedHashMap<>();
        weighted.put(Generator.constant(new Command.CreateAccount(session)), 2);
        weighted.put(Generator.constant(new Command.Transfer(session)), 5);
        weighted.put(Generator.constant(new Command.BalancedPost(session)), 4);
        weighted.put(Generator.constant(new Command.MixedLayers(session)), 1);
        weighted.put(Generator.constant(new Command.ForcedDebit(session)), 1);
        weighted.put(Generator.constant(new Command.Hold(session)), 2);
        weighted.put(Generator.constant(new Command.ReleaseHold(session)), 2);
        weighted.put(Generator.constant(new Command.Fx(session)), 1);
        weighted.put(Generator.constant(new Command.Reverse(session)), 3);
        weighted.put(Generator.constant(new Command.ReversalByPost(session)), 1);
        weighted.put(Generator.constant(new Command.Unbalanced(session)), 1);
        weighted.put(Generator.constant(new Command.CurrencyMismatch(session)), 1);
        weighted.put(Generator.constant(new Command.ZeroAmount(session)), 1);
        weighted.put(Generator.constant(new Command.UnknownAccount(session)), 1);
        return Generator.frequency(weighted);
    }

    /** Every currency gets an account, plus a few random extras (FR-1.1). */
    static Generator<List<LedgerOp.CreateAccount>> chartOfAccounts() {
        return Generator.from(data -> {
            List<LedgerOp.CreateAccount> chart = new ArrayList<>();
            for (CurrencyCode currency : CurrencyCode.values()) {
                AccountType type = data.generate(ACCOUNT_TYPES);
                long limit = data.generate(OVERDRAFT_LIMITS);
                chart.add(new LedgerOp.CreateAccount(type, currency, limit));
            }
            for (LedgerOp.CreateAccount extra : data.generate(Generator.listsOf(IntDistribution.uniform(1, 4),
                    accountSpec()))) {
                chart.add(extra);
            }
            return chart;
        });
    }

    private static Generator<LedgerOp.CreateAccount> accountSpec() {
        return Generator.from(data -> new LedgerOp.CreateAccount(
                data.generate(ACCOUNT_TYPES), data.generate(CURRENCIES), data.generate(OVERDRAFT_LIMITS)));
    }

    private static Generator<CurrencyCode> weightedCurrencies() {
        LinkedHashMap<Generator<? extends CurrencyCode>, Integer> weighted = new LinkedHashMap<>();
        weighted.put(Generator.constant(CurrencyCode.CAD), 5);
        weighted.put(Generator.constant(CurrencyCode.USD), 4);
        weighted.put(Generator.constant(CurrencyCode.EUR), 2);
        weighted.put(Generator.constant(CurrencyCode.JPY), 2);
        return Generator.frequency(weighted);
    }

    private static Generator<Layer> weightedLayers() {
        LinkedHashMap<Generator<? extends Layer>, Integer> weighted = new LinkedHashMap<>();
        weighted.put(Generator.constant(Layer.POSTED), 8);
        weighted.put(Generator.constant(Layer.PENDING), 2);
        weighted.put(Generator.constant(Layer.ENCUMBERED), 1);
        return Generator.frequency(weighted);
    }

    /**
     * An account of the given currency, creating one when none exists yet (which can happen when
     * shrinking removed the commands that created it). Returns the account's model index.
     */
    private static int accountOf(ImperativeCommand.Environment env, LedgerSession session, CurrencyCode currency,
                                 String role) {
        List<Integer> candidates = session.accountIndexes(currency);
        if (candidates.isEmpty()) {
            env.logMessage("no " + currency + " account yet; creating one for " + role);
            return createAccount(env, session, currency, role);
        }
        int pick = env.generateValue(Generator.integers(0, candidates.size() - 1), role + " account %d");
        return candidates.get(pick);
    }

    private static int createAccount(ImperativeCommand.Environment env, LedgerSession session, CurrencyCode currency,
                                     String role) {
        AccountType type = env.generateValue(ACCOUNT_TYPES, role + " account type %s");
        long limit = env.generateValue(OVERDRAFT_LIMITS, role + " overdraft limit %d");
        session.executeAndCheck(new LedgerOp.CreateAccount(type, currency, limit));
        return session.lastAccountIndex();
    }

    /**
     * A balanced group of {@code size} postings in one currency and layer: {@code size - 1} random
     * non-zero legs plus one leg carrying the negated sum. The balancing amount is never zero.
     */
    private static List<LedgerOp.Posting> balancedPostings(ImperativeCommand.Environment env, LedgerSession session,
                                                           CurrencyCode currency, Layer layer, int size, String role) {
        List<LedgerOp.Posting> postings = new ArrayList<>(size);
        long sum = 0;
        for (int i = 0; i < size - 1; i++) {
            int account = accountOf(env, session, currency, role);
            long amount = env.generateValue(AMOUNTS, role + " amount %d");
            postings.add(new LedgerOp.Posting(account, amount, currency, layer));
            sum = Math.addExact(sum, amount);
        }
        if (sum == 0) {
            LedgerOp.Posting first = postings.get(0);
            postings.set(0, new LedgerOp.Posting(first.accountIndex(), first.amountMinor() + 1, currency, layer));
            sum = 1;
        }
        int balancing = accountOf(env, session, currency, role + " balancing");
        postings.add(new LedgerOp.Posting(balancing, Math.negateExact(sum), currency, layer));
        return postings;
    }

    private static List<LedgerOp.Posting> holdPostings(ImperativeCommand.Environment env, LedgerSession session,
                                                       String role) {
        CurrencyCode currency = env.generateValue(CURRENCIES, role + " currency %s");
        int debit = accountOf(env, session, currency, role + " debit");
        int credit = accountOf(env, session, currency, role + " credit");
        long amount = env.generateValue(SMALL_AMOUNTS, role + " amount %d");
        return List.of(
                new LedgerOp.Posting(debit, amount, currency, Layer.ENCUMBERED),
                new LedgerOp.Posting(credit, -amount, currency, Layer.ENCUMBERED));
    }

    /**
     * Picks an entry to reverse, biased towards already-reversed ones to exercise double reversal.
     * Successful reversals are restricted to entries whose correction cannot take an account below
     * its overdraft limit (a reversal skips the funds guard by design, FR-1.3/FR-1.6); a repeated
     * reversal is always a candidate because it only produces {@code ALREADY_REVERSED}.
     */
    private static int pickEntry(ImperativeCommand.Environment env, LedgerSession session) {
        List<Integer> reversed = session.reversedEntryIndexes();
        List<Integer> candidates = new ArrayList<>();
        List<Integer> alreadyReversed = new ArrayList<>();
        for (int index = 0; index < session.entryCount(); index++) {
            if (reversed.contains(index)) {
                candidates.add(index);
                alreadyReversed.add(index);
            } else if (session.correctionIsSafe(index)) {
                candidates.add(index);
            }
        }
        if (candidates.isEmpty()) {
            env.logMessage("no correction-safe entry to reverse; posting a pending-layer transfer to reverse");
            int from = accountOf(env, session, CurrencyCode.CAD, "fallback source");
            int to = accountOf(env, session, CurrencyCode.CAD, "fallback target");
            long amount = env.generateValue(SMALL_AMOUNTS, "fallback transfer amount %d");
            session.executeAndCheck(new LedgerOp.Post(EntryType.TRANSFER, "fallback transfer",
                    List.of(new LedgerOp.Posting(to, amount, CurrencyCode.CAD, Layer.PENDING),
                            new LedgerOp.Posting(from, -amount, CurrencyCode.CAD, Layer.PENDING))));
            return session.entryCount() - 1;
        }
        boolean pickReversed = !alreadyReversed.isEmpty()
                && env.generateValue(Generator.booleans(), "target an already reversed entry %s");
        List<Integer> pool = pickReversed ? alreadyReversed : candidates;
        int pick = env.generateValue(Generator.integers(0, pool.size() - 1), "entry %d");
        return pool.get(pick);
    }

    /** The command implementations: one ledger operation (or a small cluster) each. */
    static final class Command {

        private Command() {
        }

        static final class CreateAccount implements ImperativeCommand {

            private final LedgerSession session;

            CreateAccount(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                AccountType type = env.generateValue(ACCOUNT_TYPES, "create account type %s");
                CurrencyCode currency = env.generateValue(CURRENCIES, "create account currency %s");
                long limit = env.generateValue(OVERDRAFT_LIMITS, "create account overdraft limit %d");
                session.executeAndCheck(new LedgerOp.CreateAccount(type, currency, limit));
            }
        }

        static final class Transfer implements ImperativeCommand {

            private final LedgerSession session;

            Transfer(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                CurrencyCode currency = env.generateValue(CURRENCIES, "transfer currency %s");
                int from = accountOf(env, session, currency, "transfer from");
                int to = accountOf(env, session, currency, "transfer to");
                long amount = env.generateValue(AMOUNTS, "transfer amount %d");
                Layer layer = env.generateValue(TRANSFER_LAYERS, "transfer layer %s");
                env.logMessage("posting a " + amount + " " + currency + " transfer in " + layer);
                session.executeAndCheck(new LedgerOp.Post(EntryType.TRANSFER, "property transfer", List.of(
                        new LedgerOp.Posting(to, amount, currency, layer),
                        new LedgerOp.Posting(from, -amount, currency, layer))));
            }
        }

        static final class BalancedPost implements ImperativeCommand {

            private final LedgerSession session;

            BalancedPost(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                CurrencyCode currency = env.generateValue(CURRENCIES, "entry currency %s");
                Layer layer = env.generateValue(LAYERS, "entry layer %s");
                int size = env.generateValue(POSTING_COUNTS, "entry postings %d");
                EntryType type = env.generateValue(BALANCED_TYPES, "entry type %s");
                env.logMessage("posting a balanced " + size + "-posting " + type + " in " + currency + "/" + layer);
                List<LedgerOp.Posting> postings = balancedPostings(env, session, currency, layer, size, "posting");
                session.executeAndCheck(new LedgerOp.Post(type, "balanced property entry", postings));
            }
        }

        static final class MixedLayers implements ImperativeCommand {

            private final LedgerSession session;

            MixedLayers(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                CurrencyCode currency = env.generateValue(CURRENCIES, "mixed entry currency %s");
                int groups = env.generateValue(Generator.integers(2, 3), "mixed entry groups %d");
                List<LedgerOp.Posting> postings = new ArrayList<>();
                for (int group = 0; group < groups; group++) {
                    Layer layer = env.generateValue(LAYERS, "mixed group layer %s");
                    int size = env.generateValue(Generator.integers(2, 5), "mixed group postings %d");
                    postings.addAll(balancedPostings(env, session, currency, layer, size, "mixed posting"));
                }
                env.logMessage("posting a " + postings.size() + "-posting entry across " + groups + " layers");
                session.executeAndCheck(new LedgerOp.Post(EntryType.PAYMENT_CAPTURE, "mixed-layer property entry",
                        postings));
            }
        }

        static final class ForcedDebit implements ImperativeCommand {

            private final LedgerSession session;

            ForcedDebit(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                EntryType type = env.generateValue(FORCED_TYPES, "forced entry type %s");
                CurrencyCode currency = env.generateValue(CURRENCIES, "forced entry currency %s");
                int debit = accountOf(env, session, currency, "forced debit");
                int credit = accountOf(env, session, currency, "forced credit");
                long amount = env.generateValue(AMOUNTS, "forced amount %d");
                env.logMessage("posting a forced " + type + " of " + amount + " " + currency);
                session.executeAndCheck(new LedgerOp.Post(type, "forced property entry", List.of(
                        new LedgerOp.Posting(debit, amount, currency, Layer.POSTED),
                        new LedgerOp.Posting(credit, -amount, currency, Layer.POSTED))));
            }
        }

        static final class Hold implements ImperativeCommand {

            private final LedgerSession session;

            Hold(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                env.logMessage("posting an ENCUMBERED hold pair");
                session.executeAndCheck(new LedgerOp.Post(EntryType.HOLD, "encumber funds",
                        holdPostings(env, session, "hold")));
            }
        }

        static final class ReleaseHold implements ImperativeCommand {

            private final LedgerSession session;

            ReleaseHold(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                List<Integer> holds = session.holdEntryIndexes();
                if (holds.isEmpty()) {
                    env.logMessage("no hold to release; posting one instead");
                    session.executeAndCheck(new LedgerOp.Post(EntryType.HOLD, "encumber funds",
                            holdPostings(env, session, "hold")));
                    return;
                }
                int pick = env.generateValue(Generator.integers(0, holds.size() - 1), "hold to release %d");
                int holdIndex = holds.get(pick);
                env.logMessage("releasing hold entry #" + holdIndex);
                session.executeAndCheck(new LedgerOp.Post(EntryType.HOLD_RELEASE, "release encumbered funds",
                        session.negatedPostings(holdIndex)));
            }
        }

        static final class Fx implements ImperativeCommand {

            private final LedgerSession session;

            Fx(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                CurrencyCode from = env.generateValue(CURRENCIES, "fx source currency %s");
                CurrencyCode to = env.generateValue(otherCurrency(from), "fx target currency %s");
                int source = accountOf(env, session, from, "fx source");
                int target = accountOf(env, session, to, "fx target");
                int sourcePosition = accountOf(env, session, from, "fx source position");
                int targetPosition = accountOf(env, session, to, "fx target position");
                long fromAmount = env.generateValue(AMOUNTS, "fx source amount %d");
                long rateUnits = env.generateValue(Generator.integers(1, 99_999), "fx rate units %d");
                BigDecimal rate = FxMath.rateRounded(BigDecimal.valueOf(rateUnits, 4).toPlainString());
                long toAmount = FxMath.convert(fromAmount, from, to, rate);
                if (toAmount == 0) {
                    toAmount = 1;
                    env.logMessage("fx conversion rounded to zero; posting one minor unit instead");
                }
                env.logMessage("converting " + fromAmount + " " + from + " to " + toAmount + " " + to + " at " + rate);
                session.executeAndCheck(new LedgerOp.Post(EntryType.FX_CONVERSION, "fx conversion", List.of(
                        new LedgerOp.Posting(target, toAmount, to, Layer.POSTED),
                        new LedgerOp.Posting(targetPosition, -toAmount, to, Layer.POSTED),
                        new LedgerOp.Posting(sourcePosition, fromAmount, from, Layer.POSTED),
                        new LedgerOp.Posting(source, -fromAmount, from, Layer.POSTED))));
            }
        }

        static final class Reverse implements ImperativeCommand {

            private final LedgerSession session;

            Reverse(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                int index = pickEntry(env, session);
                env.logMessage("reversing entry #" + index);
                session.executeAndCheck(new LedgerOp.Reverse(index, "property rollback"));
            }
        }

        static final class ReversalByPost implements ImperativeCommand {

            private final LedgerSession session;

            ReversalByPost(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                int index = pickEntry(env, session);
                env.logMessage("posting the reversal of entry #" + index);
                session.executeAndCheck(new LedgerOp.Post(EntryType.REVERSAL, "reversal of entry " + index,
                        session.negatedPostings(index), index, null));
            }
        }

        static final class Unbalanced implements ImperativeCommand {

            private final LedgerSession session;

            Unbalanced(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                CurrencyCode currency = env.generateValue(CURRENCIES, "fault currency %s");
                String kind = env.generateValue(Generator.sampledFrom(
                        "non-zero sum", "too few postings", "too many postings"), "fault kind %s");
                List<LedgerOp.Posting> postings = switch (kind) {
                    case "too few postings" -> {
                        int account = accountOf(env, session, currency, "fault posting");
                        long amount = env.generateValue(SMALL_AMOUNTS, "fault amount %d");
                        yield List.of(new LedgerOp.Posting(account, amount, currency, Layer.POSTED));
                    }
                    case "too many postings" -> {
                        List<LedgerOp.Posting> tooMany = new ArrayList<>(balancedPostings(env, session, currency,
                                Layer.POSTED, 100, "fault posting"));
                        int account = accountOf(env, session, currency, "fault extra posting");
                        tooMany.add(new LedgerOp.Posting(account, 1, currency, Layer.POSTED));
                        yield tooMany;
                    }
                    default -> {
                        int size = env.generateValue(Generator.integers(2, 4), "fault entry size %d");
                        List<LedgerOp.Posting> balanced = new ArrayList<>(balancedPostings(env, session, currency,
                                Layer.POSTED, size, "fault posting"));
                        int index = env.generateValue(Generator.integers(0, balanced.size() - 1),
                                "fault posting index %d");
                        long delta = env.generateValue(Generator.sampledFrom(1L, -1L, 7L, -7L), "fault delta %d");
                        LedgerOp.Posting original = balanced.get(index);
                        long amount = original.amountMinor() + delta;
                        if (amount == 0) {
                            amount = original.amountMinor() - delta;
                        }
                        balanced.set(index, new LedgerOp.Posting(original.accountIndex(), amount, currency,
                                Layer.POSTED));
                        yield balanced;
                    }
                };
                env.logMessage("posting a deliberately unbalanced entry (" + kind + ")");
                session.executeAndCheck(new LedgerOp.Post(EntryType.TRANSFER, "deliberately unbalanced " + kind,
                        postings, LedgerOp.NO_REVERSAL, RejectionCode.UNBALANCED));
            }
        }

        static final class CurrencyMismatch implements ImperativeCommand {

            private final LedgerSession session;

            CurrencyMismatch(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                CurrencyCode currency = env.generateValue(CURRENCIES, "mismatch account currency %s");
                int account = accountOf(env, session, currency, "mismatch account");
                CurrencyCode other = env.generateValue(otherCurrency(currency), "mismatch posting currency %s");
                long amount = env.generateValue(SMALL_AMOUNTS, "mismatch amount %d");
                env.logMessage("posting " + other + " on a " + currency + " account");
                session.executeAndCheck(new LedgerOp.Post(EntryType.TRANSFER, "deliberately mismatched currency",
                        List.of(
                                new LedgerOp.Posting(account, amount, other, Layer.POSTED),
                                new LedgerOp.Posting(account, -amount, currency, Layer.POSTED)),
                        LedgerOp.NO_REVERSAL, RejectionCode.CURRENCY_MISMATCH));
            }
        }

        static final class ZeroAmount implements ImperativeCommand {

            private final LedgerSession session;

            ZeroAmount(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                CurrencyCode currency = env.generateValue(CURRENCIES, "zero-amount currency %s");
                int account = accountOf(env, session, currency, "zero-amount account");
                int other = accountOf(env, session, currency, "zero-amount other account");
                long amount = env.generateValue(SMALL_AMOUNTS, "zero-amount counterweight %d");
                env.logMessage("posting a deliberately zero-amount entry");
                session.executeAndCheck(new LedgerOp.Post(EntryType.TRANSFER, "deliberately zero amount",
                        List.of(
                                new LedgerOp.Posting(account, 0, currency, Layer.POSTED),
                                new LedgerOp.Posting(other, -amount, currency, Layer.POSTED)),
                        LedgerOp.NO_REVERSAL, RejectionCode.ZERO_AMOUNT));
            }
        }

        static final class UnknownAccount implements ImperativeCommand {

            private final LedgerSession session;

            UnknownAccount(LedgerSession session) {
                this.session = session;
            }

            @Override
            public void performCommand(Environment env) {
                CurrencyCode currency = env.generateValue(CURRENCIES, "unknown-account currency %s");
                int known = accountOf(env, session, currency, "unknown-account counterweight");
                long amount = env.generateValue(SMALL_AMOUNTS, "unknown-account amount %d");
                env.logMessage("posting against an account that does not exist");
                session.executeAndCheck(new LedgerOp.Post(EntryType.TRANSFER, "deliberately unknown account",
                        List.of(
                                new LedgerOp.Posting(LedgerOp.UNKNOWN_ACCOUNT, amount, currency, Layer.POSTED),
                                new LedgerOp.Posting(known, -amount, currency, Layer.POSTED)),
                        LedgerOp.NO_REVERSAL, RejectionCode.UNKNOWN_ACCOUNT));
            }
        }
    }

    private static Generator<CurrencyCode> otherCurrency(CurrencyCode currency) {
        List<CurrencyCode> others = new ArrayList<>();
        for (CurrencyCode candidate : CurrencyCode.values()) {
            if (candidate != currency) {
                others.add(candidate);
            }
        }
        return Generator.sampledFrom(others);
    }
}
