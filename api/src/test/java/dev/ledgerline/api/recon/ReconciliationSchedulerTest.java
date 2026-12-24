package dev.ledgerline.api.recon;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.ledgerline.sim.SimClock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** One file that can't be reconciled doesn't hold up the other, and only that one is tried again. */
class ReconciliationSchedulerTest {

    private static final Instant T0 = Instant.parse("2026-10-17T06:00:00Z");
    private static final LocalDate DUE = LocalDate.of(2026, 10, 16);

    @Test
    void aFailedFileIsTriedAgainWithoutRepeatingTheOther() {
        ReconciliationService service = mock(ReconciliationService.class);
        when(service.run(ReconRunType.CARD, DUE)).thenThrow(new IllegalStateException("no file"))
                .thenReturn(completed(ReconRunType.CARD));
        when(service.run(ReconRunType.RAIL, DUE)).thenReturn(completed(ReconRunType.RAIL));
        ReconciliationScheduler scheduler = new ReconciliationScheduler(service, SimClock.at(T0));

        scheduler.runDue();
        scheduler.runDue();
        scheduler.runDue();

        verify(service, times(2)).run(ReconRunType.CARD, DUE);
        verify(service, times(1)).run(ReconRunType.RAIL, DUE);
    }

    private static ReconRun completed(ReconRunType type) {
        return new ReconRun("rr_1", type, DUE, "completed", "0", 0, Map.of(), T0, T0);
    }
}
