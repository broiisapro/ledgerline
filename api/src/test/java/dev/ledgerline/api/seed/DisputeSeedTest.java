package dev.ledgerline.api.seed;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/**
 * The dispute seed search matches the simulator's own draw: the chosen seed makes the first key win
 * and the second lose, so the demo always shows one dispute of each outcome.
 */
class DisputeSeedTest {

    @Test
    void theFoundSeedMakesOneWinAndTheOtherLose() {
        long seed = DisputeSeed.find("pi_alpha:attempt_1", "pi_beta:attempt_1");

        assertTrue(DisputeSeed.wins(seed, "pi_alpha:attempt_1"));
        assertFalse(DisputeSeed.wins(seed, "pi_beta:attempt_1"));
    }

    @Test
    void theSameSeedAndKeyAlwaysProduceTheSameOutcome() {
        long seed = 20261017L;

        assertTrue(DisputeSeed.wins(seed, "pi_alpha:attempt_1")
                == DisputeSeed.wins(seed, "pi_alpha:attempt_1"));
        assertTrue(LongStream.range(1, 50)
                .anyMatch(candidate -> DisputeSeed.wins(candidate, "pi_alpha:attempt_1")
                        != DisputeSeed.wins(candidate + 1, "pi_alpha:attempt_1")),
                "the outcome must change with the seed");
    }
}
