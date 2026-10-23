package dev.ledgerline.core.fixtures.gen;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.jetbrains.jetCheck.PropertyChecker;
import org.jetbrains.jetCheck.PropertyFalsified;

/**
 * Runs a stateful property tier: batches of jetCheck scenarios until at least the requested number
 * of ledger operations has been performed, then prints the FR-1.25 line
 * {@code PROPERTY RUN: <n> operations, <s> sequences, seed=<seed>, violations=0}.
 *
 * <p>The PR tier ({@code :ledger-core:propertyTest}, 100,000 operations) and the nightly tier
 * ({@code :ledger-core:propertyTestNightly}, 1,000,000 operations) run the same code with a
 * different {@code -Pledgerline.prop.ops}. Batching keeps one jetCheck call from having to own the
 * whole budget: every batch uses a seed derived deterministically from {@code
 * -Pledgerline.prop.seed}, so a run is reproducible, and operations are counted as they execute.
 *
 * <p>On a violation the run stops, no {@code PROPERTY RUN} line is printed, and the thrown
 * {@link AssertionError} carries jetCheck's shrunk minimal sequence and its {@code rechecking}
 * string, which reproduces the failure on its own.
 */
public final class LedgerPropertyRunner {

    private static final int SEQUENCES_PER_BATCH = 1_000;
    private static final long SEED_STRIDE = 0x9E3779B97F4A7C15L;

    private LedgerPropertyRunner() {
    }

    public static void run(long operationsTarget, long seed, Supplier<LedgerUnderTest> underTestFactory) {
        run(operationsTarget, seed, SEQUENCES_PER_BATCH, underTestFactory);
    }

    /**
     * The same run with an explicit batch size. The Postgres tier uses smaller batches because the
     * loop stops only at a batch boundary: a smaller batch keeps the overshoot above the requested
     * budget, and therefore the wall time, proportional (FR-1.25's PR tier is time-boxed).
     */
    public static void run(long operationsTarget, long seed, int sequencesPerBatch,
            Supplier<LedgerUnderTest> underTestFactory) {
        AtomicLong operations = new AtomicLong();
        long sequences = 0;
        for (long batch = 0; operations.get() < operationsTarget; batch++) {
            try {
                checkBatch(seed + batch * SEED_STRIDE, sequencesPerBatch, underTestFactory, operations);
            } catch (PropertyFalsified falsified) {
                throw new AssertionError("ledger property violated after " + operations.get() + " operations in "
                        + sequences + " completed sequences (seed=" + seed + ", violations=1)\n" + falsified.getMessage(),
                        falsified);
            } catch (RuntimeException failure) {
                throw new AssertionError("the property run failed after " + operations.get() + " operations in "
                        + sequences + " sequences (seed=" + seed + "): " + failure, failure);
            }
            sequences += sequencesPerBatch;
        }
        System.out.println("PROPERTY RUN: " + operations.get() + " operations, " + sequences + " sequences, seed="
                + seed + ", violations=0");
    }

    @SuppressWarnings("deprecation") // withSeed is how -Pledgerline.prop.seed reproduces a run (FR-1.25)
    private static void checkBatch(long batchSeed, int sequencesPerBatch,
            Supplier<LedgerUnderTest> underTestFactory, AtomicLong operations) {
        PropertyChecker.customized()
                .withSeed(batchSeed)
                .withIterationCount(sequencesPerBatch)
                .silent()
                .checkScenarios(() -> LedgerCommands.scenario(underTestFactory, increment -> operations.addAndGet(increment)));
    }
}
