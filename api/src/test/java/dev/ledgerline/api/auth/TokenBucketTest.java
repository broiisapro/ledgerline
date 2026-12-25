package dev.ledgerline.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The arithmetic of a key's bucket, on instants the test chooses. */
class TokenBucketTest {

    private static final RateLimit LIMIT = new RateLimit(100, 200);
    private static final Instant START = Instant.parse("2027-01-04T12:00:00Z");
    private static final Duration LEASE = Duration.ofSeconds(10);
    /** Short enough that leases also run out in the middle of a random run. */
    private static final Duration SHORT_LEASE = Duration.ofSeconds(1);

    private TokenBucket bucket = TokenBucket.full(LIMIT, START);

    @Test
    void aFullBucketHoldsOneBurst() {
        int granted = 0;
        for (int i = 0; i < 50; i++) {
            granted += take("a", START);
        }
        assertEquals(200, granted);
    }

    @Test
    void tokensArriveAtTheRateAndPartsAreKept() {
        drain(START);

        assertEquals(0, take("a", START.plusMillis(9)), "9 ms bring nine tenths of a token");
        assertEquals(1, take("a", START.plusMillis(10)));
        assertEquals(0, take("a", START.plusMillis(15)));
        assertEquals(1, take("a", START.plusMillis(20)), "two halves make a whole");
        assertEquals(18, take("a", START.plusMillis(200)));
    }

    @Test
    void aRefillStopsAtOneBurst() {
        drain(START);
        assertEquals(200, drain(START.plus(Duration.ofDays(400))));
    }

    @Test
    void whatAnotherInstanceHoldsIsNotRefilled() {
        assertEquals(20, take("idle", START));

        Instant later = START.plusSeconds(5);
        assertEquals(180, drain(later), "20 more can still be sent by the other instance");
    }

    @Test
    void anInstanceThatStoppedDoesNotShrinkTheBucketForever() {
        take("gone", START);
        assertEquals(180, drain(START.plus(LEASE)), "until now it could have sent its 20");
        assertEquals(200, drain(START.plus(LEASE).plusSeconds(2)));
    }

    @Test
    void whatArrivesWhileALeaseIsHeldDoesNotMakeAnExtraBurst() {
        assertEquals(20, take("a", START));

        // holds on to the 20 for a while, sends them all at once and asks for more in the same instant
        Instant later = START.plusSeconds(5);
        assertEquals(180, drain(later), "with the 20 just sent this is one full burst");
    }

    @Test
    void whatArrivesAfterALeaseWasSpentCounts() {
        take("a", START);

        Instant later = START.plusSeconds(5);
        assertEquals(20, takeAfterSpending("a", START, later));
        assertEquals(180, drain(later), "a full burst again, because nothing was held meanwhile");
    }

    @Test
    void anInstanceBehindTheOthersNeverMovesTheBucketBack() {
        drain(START.plusSeconds(1));

        assertEquals(0, take("behind", START));
        assertEquals(START.plusSeconds(1), bucket.refilledAt());
        assertEquals(1, take("a", START.plusSeconds(1).plusMillis(10)), "time already counted isn't counted again");
    }

    @Test
    void aClockThatWasSetBackDoesNotBlockTheKey() {
        Instant advanced = START.plus(Duration.ofDays(30));
        drain(advanced);
        take("other", advanced);

        assertEquals(0, take("a", START), "setting the clock back brings no tokens");
        assertEquals(20, take("a", START.plusMillis(200)));
        assertEquals(20, takeAfterSpending("a", START.plusMillis(200), START.plusSeconds(3)));
        assertEquals(180, drain(START.plusSeconds(3)), "a full burst: the lease from the old time doesn't count");
    }

    @Test
    void aLowerLimitAppliesAtOnce() {
        RateLimit lower = LIMIT.withRate(5);

        assertEquals(10, lower.burst());
        assertEquals(1, bucket.take("a", START, lower, START, LEASE).granted());
        assertEquals(9 * RateLimit.MICROS_PER_TOKEN, bucket.take("a", START, lower, START, LEASE).bucket().tokensMicro());
    }

    @ParameterizedTest
    @CsvSource({"100, 200, 20", "10000, 20000, 20", "25, 50, 5", "5, 10, 1", "1, 2, 1", "1000000, 2000000, 20"})
    void aKeysOwnRateScalesTheBurstAndTheLease(int perSecond, int burst, int lease) {
        RateLimit own = LIMIT.withRate(perSecond);
        assertEquals(burst, own.burst());
        assertEquals(lease, own.leaseSize());
    }

    /**
     * Several instances take and spend at random times, idle ones included. In every stretch of time
     * the requests sent must fit one burst plus what arrives in that time, exactly.
     */
    @ParameterizedTest
    @CsvSource({"1", "2", "3", "5"})
    void instancesTogetherNeverExceedTheLimit(int instances) {
        Random random = new Random(20_270_104L + instances);
        for (int run = 0; run < 60; run++) {
            bucket = TokenBucket.full(LIMIT, START);
            int[] held = new int[instances];
            Instant[] until = new Instant[instances];
            Instant[] released = new Instant[instances];
            Arrays.fill(released, START);
            List<Instant> sent = new ArrayList<>();
            Instant now = START;
            for (int step = 0; step < 400; step++) {
                now = now.plusNanos(1_000L * switch (random.nextInt(20)) {
                    case 0, 1 -> random.nextInt(3_000_000);
                    case 2, 3, 4, 5 -> random.nextInt(200_000);
                    default -> random.nextInt(300);
                });
                int instance = random.nextInt(instances);
                for (int wanted = random.nextInt(60); wanted > 0; wanted--) {
                    if (held[instance] == 0 || !until[instance].isAfter(now)) {
                        if (held[instance] > 0) {
                            released[instance] = until[instance];
                        }
                        TokenBucket.Taken taken = bucket.take("instance-" + instance, released[instance], LIMIT, now,
                                SHORT_LEASE);
                        bucket = taken.bucket();
                        held[instance] = taken.granted();
                        until[instance] = now.plus(SHORT_LEASE);
                    }
                    if (held[instance] == 0) {
                        break;
                    }
                    held[instance]--;
                    released[instance] = now;
                    sent.add(now);
                }
            }
            assertWithinLimit(sent);
        }
    }

    /** With tokens counted in time: request {@code j} may not come before request {@code i} allows it. */
    private static void assertWithinLimit(List<Instant> sent) {
        assertTrue(sent.size() > 200, "the run must reach the limit, it sent " + sent.size());
        // the most that had been allowed but unused at any earlier request, in millionths
        long earliestAllowance = Long.MIN_VALUE;
        for (int i = 0; i < sent.size(); i++) {
            long micros = Duration.between(START, sent.get(i)).toNanos() / 1_000;
            long usedBeforeMinusArrived = i * RateLimit.MICROS_PER_TOKEN - micros * LIMIT.perSecond();
            earliestAllowance = i == 0 ? usedBeforeMinusArrived : Math.min(earliestAllowance, usedBeforeMinusArrived);
            long inWorstWindow = usedBeforeMinusArrived + RateLimit.MICROS_PER_TOKEN - earliestAllowance;
            assertTrue(inWorstWindow <= LIMIT.burstMicro(),
                    "request " + i + " exceeds the limit by " + (inWorstWindow - LIMIT.burstMicro()) + " millionths");
        }
    }

    private int drain(Instant now) {
        int granted = 0;
        for (int last = -1; last != 0; granted += last) {
            last = take("a", now);
        }
        return granted;
    }

    /** Takes for an instance that has spent its previous lease just now. */
    private int take(String instance, Instant now) {
        return takeAfterSpending(instance, now, now);
    }

    private int takeAfterSpending(String instance, Instant spentAt, Instant now) {
        TokenBucket.Taken taken = bucket.take(instance, spentAt, LIMIT, now, LEASE);
        bucket = taken.bucket();
        return taken.granted();
    }
}
