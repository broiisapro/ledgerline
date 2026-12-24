package dev.ledgerline.api.web.rails;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.idempotency.IdempotencyContext;
import dev.ledgerline.api.idempotency.IdempotencyManaged;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.rails.MoneyRequest;
import dev.ledgerline.api.rails.MoneyRequestException;
import dev.ledgerline.api.rails.MoneyRequestRail;
import dev.ledgerline.api.rails.MoneyRequestStatus;
import dev.ledgerline.api.rails.MoneyRequests;
import dev.ledgerline.api.rails.MoneyRequests.NewMoneyRequest;
import dev.ledgerline.api.rails.RailClient.RailStatus;
import dev.ledgerline.api.web.payments.PaymentResponseRenderer;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code /v1/money_requests}: asking a payer for money over the bank rail. */
@RestController
@RequestMapping("/v1/money_requests")
public class MoneyRequestsController {

    private final MoneyRequests requests;
    private final MoneyRequestRail rail;
    private final MerchantLedgers ledgers;
    private final IdempotencyContext idempotency;
    private final PaymentResponseRenderer responses;
    private final CurrentMerchant currentMerchant;

    public MoneyRequestsController(MoneyRequests requests, MoneyRequestRail rail, MerchantLedgers ledgers,
            IdempotencyContext idempotency, PaymentResponseRenderer responses, CurrentMerchant currentMerchant) {
        this.requests = requests;
        this.rail = rail;
        this.ledgers = ledgers;
        this.idempotency = idempotency;
        this.responses = responses;
        this.currentMerchant = currentMerchant;
    }

    /**
     * The request, its event and the stored response commit together before the rail is called. If
     * the process dies in between, a repeated call returns the same request instead of asking the
     * payer twice, and the worker sends it. So the response never has a {@code rail_ref}.
     */
    @IdempotencyManaged
    @PostMapping
    public ResponseEntity<byte[]> create(@RequestBody NewMoneyRequest body) {
        MerchantId merchant = currentMerchant.require();
        Stored stored = ledgers.inRetryingTransaction(() -> {
            MoneyRequest created = requests.create(merchant, body);
            return new Stored(created, store(HttpStatus.CREATED, created));
        });
        rail.send(stored.request());
        return stored.response();
    }

    @GetMapping
    public MoneyRequestList list(@RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int limit) {
        Page<MoneyRequest> page = requests.list(currentMerchant.require(),
                Optional.ofNullable(status).map(MoneyRequestsController::status),
                cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return new MoneyRequestList(page.items().stream().map(MoneyRequest::representation).toList(),
                page.next().map(Cursor::value).orElse(null));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return requests.require(currentMerchant.require(), id).representation();
    }

    /**
     * The rail decides: if the payer was faster, that outcome is applied here and the answer is a
     * {@code 409}.
     */
    @IdempotencyManaged
    @PostMapping("/{id}/cancel")
    public ResponseEntity<byte[]> cancel(@PathVariable String id) {
        MoneyRequest open = requests.require(currentMerchant.require(), id);
        if (open.status().terminal()) {
            throw MoneyRequestException.notAllowedIn(open.status());
        }
        RailStatus answer = rail.withdraw(open);
        Stored stored = ledgers.inRetryingTransaction(() -> {
            MoneyRequest ended = requests.apply(id, answer);
            return new Stored(ended,
                    ended.status() == MoneyRequestStatus.CANCELLED ? store(HttpStatus.OK, ended) : null);
        });
        if (stored.response() == null) {
            throw MoneyRequestException.notAllowedIn(stored.request().status());
        }
        return stored.response();
    }

    private ResponseEntity<byte[]> store(HttpStatus status, MoneyRequest request) {
        byte[] body = responses.render("MoneyRequest", request.representation(), currentMerchant.apiVersion());
        return idempotency.complete(ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    private static MoneyRequestStatus status(String value) {
        return MoneyRequestStatus.fromWire(value).orElseThrow(() -> MoneyRequestException.invalidRequest(
                "status must be one of requested, accepted, declined, expired, cancelled"));
    }

    /** The contract's {@code MoneyRequestList}; {@code next_cursor} is null on the last page. */
    public record MoneyRequestList(List<Map<String, Object>> data, String nextCursor) {
    }

    private record Stored(MoneyRequest request, ResponseEntity<byte[]> response) {
    }
}
