package dev.ledgerline.api.web.payouts;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.payouts.PayoutSchedule;
import dev.ledgerline.api.payouts.PayoutScheduleMode;
import dev.ledgerline.api.payouts.PayoutScheduleService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The payout schedule surface (FR-1.16): {@code GET} reads it, {@code PUT} sets a daily UTC hour or
 * manual. New merchants start {@code manual} (see {@code PayoutScheduleDefaults}).
 */
@RestController
@RequestMapping("/v1/payout_schedule")
public class PayoutScheduleController {

    private final PayoutScheduleService schedules;
    private final CurrentMerchant currentMerchant;

    public PayoutScheduleController(PayoutScheduleService schedules, CurrentMerchant currentMerchant) {
        this.schedules = schedules;
        this.currentMerchant = currentMerchant;
    }

    /** {@code GET /v1/payout_schedule}. */
    @GetMapping
    public PayoutScheduleResponse get() {
        return PayoutScheduleResponse.from(schedules.get(currentMerchant.require()));
    }

    /** {@code PUT /v1/payout_schedule}; {@code hour_utc} is required for {@code daily}. */
    @PutMapping
    public PayoutScheduleResponse update(@Valid @RequestBody UpdatePayoutScheduleRequest request) {
        PayoutScheduleMode mode = PayoutScheduleMode.fromWire(request.mode())
                .orElseThrow(() -> new IllegalArgumentException("mode must be `daily` or `manual`"));
        PayoutSchedule updated = schedules.update(currentMerchant.require(), mode, request.hourUtc());
        return PayoutScheduleResponse.from(updated);
    }

    /** The contract's {@code UpdatePayoutScheduleRequest}. */
    public record UpdatePayoutScheduleRequest(@NotNull String mode,
            @Min(0) @Max(23) Integer hourUtc) {
    }

    /** The contract's {@code PayoutSchedule}; {@code hour_utc} is omitted for a manual schedule. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PayoutScheduleResponse(String mode, Integer hourUtc, OffsetDateTime updatedAt) {

        static PayoutScheduleResponse from(PayoutSchedule schedule) {
            return new PayoutScheduleResponse(schedule.mode().wireName(), schedule.hourUtc().orElse(null),
                    OffsetDateTime.ofInstant(schedule.updatedAt(), ZoneOffset.UTC));
        }
    }
}
