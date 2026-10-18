package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.core.IntegrityReport;
import dev.ledgerline.core.TrialBalance;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The reporting surface (FR-1.8): the trial balance, current or as of an instant. Every row's net
 * is zero at every point in time, which is the project's central invariant.
 */
@RestController
@RequestMapping("/v1/ledger")
public class LedgerReportingController {

    private final MerchantLedgers ledgers;
    private final CurrentMerchant currentMerchant;
    private final Clock clock;

    public LedgerReportingController(MerchantLedgers ledgers, CurrentMerchant currentMerchant, Clock clock) {
        this.ledgers = ledgers;
        this.currentMerchant = currentMerchant;
        this.clock = clock;
    }

    /** {@code GET /v1/ledger/trial_balance}; the inclusive {@code as_of} is optional. */
    @GetMapping("/trial_balance")
    public TrialBalanceResponse trialBalance(@RequestParam(name = "as_of", required = false) Instant asOf) {
        TrialBalance trialBalance = ledgers.forMerchant(currentMerchant.require())
                .trialBalance(asOf == null ? Optional.empty() : Optional.of(asOf));
        return TrialBalanceResponse.from(trialBalance, asOf == null ? clock.instant() : asOf);
    }

    /** {@code GET /v1/ledger/integrity}; projections versus the recomputed postings (FR-1.17). */
    @GetMapping("/integrity")
    public IntegrityReportResponse integrity() {
        IntegrityReport report = ledgers.forMerchant(currentMerchant.require()).verifyIntegrity();
        return IntegrityReportResponse.from(report, OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }
}
