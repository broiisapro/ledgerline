package dev.ledgerline.api.web.reports;

import dev.ledgerline.api.readmodels.ReadModelStatus;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /v1/read_models/status}. */
@RestController
public class ReadModelStatusController {

    private final ReadModelStatus status;

    public ReadModelStatusController(ReadModelStatus status) {
        this.status = status;
    }

    @GetMapping("/v1/read_models/status")
    public ReadModelStatusResponse get() {
        return new ReadModelStatusResponse(status.enabled(), status.consumers().stream()
                .map(consumer -> new ConsumerLag(consumer, status.lag(consumer).toMillis()))
                .toList());
    }

    /** The contract's {@code ReadModelStatus}. */
    public record ReadModelStatusResponse(boolean enabled, List<ConsumerLag> consumers) {
    }

    /** The contract's {@code ReadModelConsumer}. */
    public record ConsumerLag(String consumer, long lagMs) {
    }
}
