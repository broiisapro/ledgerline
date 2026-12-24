package dev.ledgerline.api.web.risk;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.idempotency.IdempotencyContext;
import dev.ledgerline.api.idempotency.IdempotencyManaged;
import dev.ledgerline.api.risk.InvalidRiskRulesException;
import dev.ledgerline.api.risk.RiskAssessment;
import dev.ledgerline.api.risk.RiskBacktest;
import dev.ledgerline.api.risk.RiskRulesFile;
import dev.ledgerline.api.risk.RiskRulesLoader;
import dev.ledgerline.api.web.ApiProblem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/** The active risk rules, and trying other ones on past payments. */
@RestController
@RequestMapping("/v1/risk")
public class RiskController {

    private final RiskRulesFile active;
    private final RiskBacktest backtest;
    private final CurrentMerchant currentMerchant;
    private final IdempotencyContext idempotency;
    private final TransactionHelper transactions;
    private final ObjectMapper json;

    public RiskController(RiskRulesFile active, RiskBacktest backtest, CurrentMerchant currentMerchant,
            IdempotencyContext idempotency, TransactionHelper transactions, ObjectMapper json) {
        this.active = active;
        this.backtest = backtest;
        this.currentMerchant = currentMerchant;
        this.idempotency = idempotency;
        this.transactions = transactions;
        this.json = json;
    }

    /** {@code GET /v1/risk/rules}: the text the active rules were read from. */
    @GetMapping("/rules")
    public RulesResponse rules() {
        return new RulesResponse(active.rules().version(), active.yaml());
    }

    /**
     * {@code POST /v1/risk/backtest}. The backtest has a read-only transaction of its own, so the
     * answer for a repeated request is stored in a second one. No field of it differs between API
     * versions.
     */
    @IdempotencyManaged
    @PostMapping("/backtest")
    public ResponseEntity<byte[]> backtest(@Valid @RequestBody BacktestRequest request) {
        RiskBacktest.Result result = backtest.run(currentMerchant.require(),
                RiskRulesLoader.parse(request.rulesYaml()), request.from(), request.to());
        byte[] body = json.writeValueAsBytes(BacktestResponse.from(result));
        return transactions.inTransaction(() -> idempotency.complete(ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)));
    }

    /** Names every problem at once, so somebody editing rules can fix them in one go. */
    @ExceptionHandler(InvalidRiskRulesException.class)
    public ProblemDetail invalidRules(InvalidRiskRulesException failure, HttpServletRequest request) {
        Object requestId = request.getAttribute(ApiProblem.REQUEST_ID_ATTRIBUTE);
        return ApiProblem.of(HttpStatus.BAD_REQUEST, "invalid_request", failure.getMessage(),
                requestId == null ? "req_unavailable" : requestId.toString());
    }

    /** The contract's {@code RiskRules}. */
    public record RulesResponse(String version, String rulesYaml) {
    }

    /** The contract's {@code RiskBacktestRequest}. */
    public record BacktestRequest(@NotNull String rulesYaml, @NotNull Instant from, @NotNull Instant to) {
    }

    /** The contract's {@code RiskBacktestResult}. */
    public record BacktestResponse(int evaluated, int changed, Map<RiskAssessment.Action, Integer> byAction,
                                   BigDecimal precision, BigDecimal recall) {

        static BacktestResponse from(RiskBacktest.Result result) {
            return new BacktestResponse(result.evaluated(), result.changed(), result.byAction(), result.precision(),
                    result.recall());
        }
    }
}
