package dev.ledgerline.api.idempotency;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.NewAccount;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The test-only endpoints the idempotency ITs drive. They are registered by
 * {@link IdempotencyTestConfiguration} and exist only in the integration-test source set.
 *
 * <p>{@code @Profile} keeps component scanning in other tests from picking the class up as a
 * scanned {@code @RestController} (the integration-test classes sit inside the application's scan
 * root); the bean is created explicitly with its constructor arguments by the test configuration.
 *
 * <p>{@link #createEffect} makes one visible, countable business effect — a ledger account through
 * agent-a's {@code MerchantLedgers} (issue #23) — and can be held open so concurrent requests
 * overlap. The managed endpoint demonstrates the Epic 04 shape: transaction one, an external-call
 * gap, then transaction two whose commit includes {@link IdempotencyContext#complete}.
 */
@RestController
@Profile("integration-test-never-scanned")
public class TestIdempotencyEndpoint {

    public static final String EFFECTS_PATH = "/v1/test/idempotency/effects";
    public static final String MANAGED_PATH = "/v1/test/idempotency/managed";
    /** Account codes of effects carry this prefix so tests can count them per merchant. */
    public static final String EFFECT_CODE_PREFIX = "effect-";

    private final MerchantLedgers ledgers;
    private final CurrentMerchant currentMerchant;
    private final TransactionHelper transactions;
    private final IdempotencyContext idempotency;
    private final TestEffectProbe probe;

    public TestIdempotencyEndpoint(MerchantLedgers ledgers, CurrentMerchant currentMerchant,
            TransactionHelper transactions, IdempotencyContext idempotency, TestEffectProbe probe) {
        this.ledgers = ledgers;
        this.currentMerchant = currentMerchant;
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.probe = probe;
    }

    @PostMapping(EFFECTS_PATH)
    public ResponseEntity<Map<String, Object>> createEffect(@RequestBody Map<String, Object> body)
            throws InterruptedException {
        probe.enter();
        try {
            String effectId = insertEffect();
            if (probe.consumeConflict()) {
                throw new ConcurrencyConflictException("injected conflict after the effect");
            }
            if (probe.failAfterEffect()) {
                throw new IllegalStateException("injected failure after the effect");
            }
            probe.awaitRelease();
            return ResponseEntity.ok(Map.of("effect_id", effectId, "echo", body));
        } finally {
            probe.exit();
        }
    }

    @IdempotencyManaged
    @PostMapping(MANAGED_PATH)
    public ResponseEntity<byte[]> managed(@RequestBody Map<String, Object> body) {
        String firstEffect = transactions.inTransaction(this::insertEffect);
        // the gap managed mode exists for: an external call between two local transactions
        return transactions.inTransaction(() -> {
            String secondEffect = insertEffect();
            return idempotency.complete(ResponseEntity.ok(Map.of(
                    "first_effect", firstEffect,
                    "second_effect", secondEffect,
                    "echo", body)));
        });
    }

    private String insertEffect() {
        String code = EFFECT_CODE_PREFIX + UUID.randomUUID();
        return ledgers.forMerchant(currentMerchant.require())
                .createAccount(new NewAccount(code, AccountType.LIABILITY, CurrencyCode.CAD,
                        "idempotency test effect", 0, Map.of()))
                .id()
                .value();
    }
}
