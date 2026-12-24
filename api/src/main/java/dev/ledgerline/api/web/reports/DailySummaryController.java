package dev.ledgerline.api.web.reports;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.readmodels.DailySummaryQuery;
import dev.ledgerline.api.readmodels.DailySummaryQuery.DailySummaryRow;
import dev.ledgerline.core.CurrencyCode;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /v1/reports/daily_summary}. */
@RestController
public class DailySummaryController {

    /** Nothing happened before; it also keeps the year 0 away from the database. */
    private static final LocalDate FIRST_DAY = LocalDate.EPOCH;
    private static final int LAST_YEAR = 9999;

    private final DailySummaryQuery summary;
    private final CurrentMerchant currentMerchant;

    public DailySummaryController(DailySummaryQuery summary, CurrentMerchant currentMerchant) {
        this.summary = summary;
        this.currentMerchant = currentMerchant;
    }

    @GetMapping("/v1/reports/daily_summary")
    public DailySummaryResponse get(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) CurrencyCode currency) {
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("from must not be after to");
        }
        if (to.getYear() > LAST_YEAR) {
            throw new IllegalArgumentException("to must be a date with a four-digit year");
        }
        return new DailySummaryResponse(summary.rows(currentMerchant.require(),
                from.isBefore(FIRST_DAY) ? FIRST_DAY : from, to, Optional.ofNullable(currency)));
    }

    /** The contract's {@code DailySummary}. */
    public record DailySummaryResponse(List<DailySummaryRow> data) {
    }
}
