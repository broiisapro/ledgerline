package dev.ledgerline.api.web.recon;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.idempotency.IdempotencyContext;
import dev.ledgerline.api.idempotency.IdempotencyManaged;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.recon.FutureSettlementDateException;
import dev.ledgerline.api.recon.ReconBreak;
import dev.ledgerline.api.recon.ReconBreakType;
import dev.ledgerline.api.recon.ReconRun;
import dev.ledgerline.api.recon.ReconRunType;
import dev.ledgerline.api.recon.ReconciliationService;
import dev.ledgerline.api.web.ApiProblem;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The reconciliation HTTP surface of FR-1.24: create a run for a UTC business date, list runs, read
 * one run, list its breaks filtered by type, and download the breaks as CSV.
 *
 * <p>Creation is {@link IdempotencyManaged} (decision K12) because the settlement file is fetched
 * outside any transaction: the handler fetches it first, then inside the run's transaction settles
 * the matched records and stores the response, so the effect and the stored response commit
 * together. Re-posting the same date (with any key) reuses the date's run and answers with the
 * stored report.
 */
@RestController
@RequestMapping("/v1/reconciliation/runs")
public class ReconciliationController {

    private final ReconciliationService reconciliation;
    private final MerchantLedgers ledgers;
    private final IdempotencyContext idempotency;
    private final ReconResponseRenderer responses;
    private final CurrentMerchant currentMerchant;

    public ReconciliationController(ReconciliationService reconciliation, MerchantLedgers ledgers,
            IdempotencyContext idempotency, ReconResponseRenderer responses, CurrentMerchant currentMerchant) {
        this.reconciliation = reconciliation;
        this.ledgers = ledgers;
        this.idempotency = idempotency;
        this.responses = responses;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/reconciliation/runs}; idempotent per date and type, 422 for a future date. */
    @IdempotencyManaged
    @PostMapping
    public ResponseEntity<byte[]> create(@Valid @RequestBody CreateReconciliationRunRequest request) {
        ReconRunType type = runType(request.runType());
        ProcessorClient.SettlementFile file = reconciliation.fetch(type, request.settlementDate());
        return ledgers.inRetryingTransaction(() -> {
            ReconRun run = reconciliation.apply(type, request.settlementDate(), file);
            byte[] body = responses.render("ReconciliationRun", ReconciliationRunResponse.from(run),
                    currentMerchant.apiVersion());
            return idempotency.complete(ResponseEntity.status(HttpStatus.CREATED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body));
        });
    }

    /** {@code GET /v1/reconciliation/runs}; newest settlement date first, cursor-paged. */
    @GetMapping
    public ReconciliationRunListResponse list(@RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        Page<ReconRun> page = reconciliation.runs(cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return new ReconciliationRunListResponse(
                page.items().stream().map(ReconciliationRunResponse::from).toList(),
                page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/reconciliation/runs/{id}}; an unknown id is a 404. */
    @GetMapping("/{id}")
    public ReconciliationRunResponse get(@PathVariable String id) {
        return ReconciliationRunResponse.from(reconciliation.findRun(id)
                .orElseThrow(() -> new NotFoundException("No such reconciliation run: " + id)));
    }

    /** {@code GET /v1/reconciliation/runs/{id}/breaks}; optionally filtered by break type. */
    @GetMapping("/{id}/breaks")
    public ReconciliationBreakListResponse breaks(@PathVariable String id,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        Page<ReconBreak> page = reconciliation.breaks(id, breakType(type),
                cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return new ReconciliationBreakListResponse(
                page.items().stream().map(ReconciliationBreakResponse::from).toList(),
                page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/reconciliation/runs/{id}/breaks.csv}; RFC 4180 with the documented header. */
    @GetMapping(value = "/{id}/breaks.csv", produces = "text/csv")
    public ResponseEntity<String> breaksCsv(@PathVariable String id) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv"))
                .body(reconciliation.breaksCsv(id));
    }

    /** The contract's 422: a settlement date after the current UTC business date. */
    @ExceptionHandler(FutureSettlementDateException.class)
    public ResponseEntity<ProblemDetail> futureDate(FutureSettlementDateException failure,
            HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(ApiProblem.of(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_request", failure.getMessage(),
                        requestId == null ? "req_unavailable" : requestId.toString()));
    }

    private static ReconRunType runType(String type) {
        return type == null ? ReconRunType.CARD : ReconRunType.fromWire(type).orElseThrow(() ->
                new IllegalArgumentException("unknown run type: " + type + " (expected card or rail)"));
    }

    private static Optional<ReconBreakType> breakType(String type) {
        if (type == null || type.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(ReconBreakType.valueOf(type));
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException("unknown break type: " + type + " (expected one of "
                    + String.join(", ", java.util.Arrays.stream(ReconBreakType.values())
                            .map(Enum::name).toList()) + ")");
        }
    }

    /** The contract's {@code CreateReconciliationRunRequest}. */
    public record CreateReconciliationRunRequest(@NotNull LocalDate settlementDate, String runType) {
    }

    /** The contract's {@code ReconciliationRunList}. */
    public record ReconciliationRunListResponse(List<ReconciliationRunResponse> data, String nextCursor) {
    }

    /** The contract's {@code ReconciliationBreakList}. */
    public record ReconciliationBreakListResponse(List<ReconciliationBreakResponse> data, String nextCursor) {
    }
}
