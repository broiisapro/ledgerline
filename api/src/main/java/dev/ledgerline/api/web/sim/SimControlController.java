package dev.ledgerline.api.web.sim;

import dev.ledgerline.api.sim.SimControlService;
import dev.ledgerline.api.sim.SimControlService.ClockView;
import dev.ledgerline.api.sim.SimFaults;
import dev.ledgerline.api.sim.SettlementRun.Result;
import java.time.LocalDate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The simulator console's controls (FR-1.29, decisions K14/K25/K45): advance the simulated clock,
 * read its current value, run settlement reconciliation for a date, read and write the processor's
 * fault injection.
 *
 * <p>Demo mode only: the controller bean exists only while {@code LEDGERLINE_DEMO_MODE} is true,
 * so outside demo mode every path here is a {@code 404 not_found}. The read of the clock accepts a
 * dashboard session or a merchant API key (the smoke check reports the instant before and after an
 * api restart); every other control is session-only, with the {@code X-CSRF-Token} header required
 * on the mutating operations ({@link SimControlSecurityConfiguration}). The two clocks move
 * together through {@link SimControlService}. Every response follows the committed contract:
 * {@code SimClock}, {@code FaultInjection} (including {@code payout_failure_rate}, K25) and
 * {@code SimSettlementResult}.
 */
@RestController
@RequestMapping("/sim-control")
@ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
class SimControlController {

    private static final long MAX_CLOCK_ADVANCE_SECONDS = 31_536_000L;

    private final SimControlService sim;

    SimControlController(SimControlService sim) {
        this.sim = sim;
    }

    /** {@code GET /sim-control/clock}: the current simulated instant (session or API key). */
    @GetMapping("/clock")
    ClockView clock() {
        return sim.now();
    }

    /** {@code POST /sim-control/clock/advance}; the contract's {@code SimClock}. */
    @PostMapping("/clock/advance")
    ClockView advance(@RequestBody AdvanceRequest request) {
        return sim.advance(requireAdvanceSeconds(request.durationSeconds()));
    }

    /** {@code POST /sim-control/settlement/run}; the contract's {@code SimSettlementResult}. */
    @PostMapping("/settlement/run")
    SettlementView settlement(@RequestBody RunSettlementRequest request) {
        if (request.settlementDate() == null) {
            throw new IllegalArgumentException("settlement_date is required");
        }
        Result result = sim.runSettlement(request.settlementDate());
        return new SettlementView(result.settlementDate(), result.recordsWritten());
    }

    /** {@code GET /sim-control/faults}; the contract's {@code FaultInjection}. */
    @GetMapping("/faults")
    SimFaults faults() {
        return sim.faults();
    }

    /** {@code PUT /sim-control/faults}; replaces the settings and answers the stored ones. */
    @PutMapping("/faults")
    SimFaults updateFaults(@RequestBody SimFaults request) {
        return sim.updateFaults(request);
    }

    private static long requireAdvanceSeconds(Long seconds) {
        if (seconds == null || seconds < 1 || seconds > MAX_CLOCK_ADVANCE_SECONDS) {
            throw new IllegalArgumentException("duration_seconds must be between 1 and "
                    + MAX_CLOCK_ADVANCE_SECONDS);
        }
        return seconds;
    }

    /** The contract's {@code AdvanceClockRequest}. */
    record AdvanceRequest(Long durationSeconds) {
    }

    /** The contract's {@code RunSimSettlementRequest}. */
    record RunSettlementRequest(LocalDate settlementDate) {
    }

    /** The contract's {@code SimSettlementResult}. */
    record SettlementView(LocalDate settlementDate, int recordsWritten) {
    }
}
