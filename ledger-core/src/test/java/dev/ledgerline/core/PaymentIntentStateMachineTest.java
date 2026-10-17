package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import dev.ledgerline.core.Transition;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * FR-1.10: the transition table is total (every state/action pair has a defined result) and the
 * legal transitions are exactly the ones the requirement lists.
 */
class PaymentIntentStateMachineTest {

    static Stream<Arguments> everyStateActionPair() {
        return Stream.of(PiState.values())
                .flatMap(state -> Stream.of(PiAction.values())
                        .map(action -> Arguments.of(state, action)));
    }

    @ParameterizedTest
    @MethodSource("everyStateActionPair")
    void everyPairHasADefinedResult(PiState state, PiAction action) {
        Transition transition = PaymentIntentStateMachine.next(state, action);
        assertNotNull(transition, () -> state + " + " + action + " has no result");
        assertNotNull(PaymentIntentStateMachine.next(state, action, PiState.SUCCEEDED));
    }

    @ParameterizedTest
    @MethodSource("everyStateActionPair")
    void resultAgreesWithTheTable(PiState state, PiAction action) {
        boolean inTable = PaymentIntentStateMachine.allowedActions(state).contains(action);
        Transition transition = PaymentIntentStateMachine.next(state, action, PiState.PARTIALLY_REFUNDED);
        if (transition instanceof Transition.Allowed allowed) {
            assertTrue(inTable, () -> state + " + " + action + " must not be allowed by the table");
            assertNotNull(allowed.next());
        } else {
            assertFalse(inTable, () -> state + " + " + action + " must be allowed by the table");
        }
    }

    @ParameterizedTest
    @MethodSource("everyStateActionPair")
    void illegalResultsListTheAllowedActions(PiState state, PiAction action) {
        Transition transition = PaymentIntentStateMachine.next(state, action, PiState.SUCCEEDED);
        if (transition instanceof Transition.Illegal illegal) {
            assertEquals(PaymentIntentStateMachine.allowedActions(state), illegal.allowed());
        }
    }

    @ParameterizedTest
    @MethodSource("everyStateActionPair")
    void removingTheHistoricalInputOnlyAffectsADisputeWin(PiState state, PiAction action) {
        Transition withHistory = PaymentIntentStateMachine.next(state, action, PiState.SUCCEEDED);
        Transition withoutHistory = PaymentIntentStateMachine.next(state, action);
        if (state == PiState.DISPUTED && action == PiAction.DISPUTE_WON) {
            assertEquals(new Transition.Allowed(PiState.SUCCEEDED), withHistory);
            assertInstanceOf(Transition.Illegal.class, withoutHistory);
        } else {
            assertEquals(withHistory, withoutHistory, () -> state + " + " + action);
        }
    }

    @Test
    void legalTransitionsFromFr110() {
        assertEquals(new Transition.Allowed(PiState.PROCESSING),
                next(PiState.REQUIRES_PAYMENT_METHOD, PiAction.CONFIRM));
        assertEquals(new Transition.Allowed(PiState.CANCELED),
                next(PiState.REQUIRES_PAYMENT_METHOD, PiAction.CANCEL));
        assertEquals(new Transition.Allowed(PiState.SUCCEEDED), next(PiState.PROCESSING, PiAction.SUCCEED));
        assertEquals(new Transition.Allowed(PiState.FAILED), next(PiState.PROCESSING, PiAction.FAIL));
        assertEquals(new Transition.Allowed(PiState.PARTIALLY_REFUNDED),
                next(PiState.SUCCEEDED, PiAction.REFUND_PARTIAL));
        assertEquals(new Transition.Allowed(PiState.REFUNDED), next(PiState.SUCCEEDED, PiAction.REFUND_FULL));
        assertEquals(new Transition.Allowed(PiState.REFUNDED),
                next(PiState.PARTIALLY_REFUNDED, PiAction.REFUND_FULL));
        assertEquals(new Transition.Allowed(PiState.PARTIALLY_REFUNDED),
                next(PiState.PARTIALLY_REFUNDED, PiAction.REFUND_PARTIAL));
        assertEquals(new Transition.Allowed(PiState.DISPUTED), next(PiState.SUCCEEDED, PiAction.DISPUTE_OPENED));
        assertEquals(new Transition.Allowed(PiState.DISPUTED),
                next(PiState.PARTIALLY_REFUNDED, PiAction.DISPUTE_OPENED));
    }

    @Test
    void disputeWonReturnsToTheStateBeforeTheDispute() {
        assertEquals(new Transition.Allowed(PiState.SUCCEEDED),
                PaymentIntentStateMachine.next(PiState.DISPUTED, PiAction.DISPUTE_WON, PiState.SUCCEEDED));
        assertEquals(new Transition.Allowed(PiState.PARTIALLY_REFUNDED),
                PaymentIntentStateMachine.next(PiState.DISPUTED, PiAction.DISPUTE_WON, PiState.PARTIALLY_REFUNDED));
    }

    @Test
    void disputeWonCannotInventAStateThatCouldNotHaveBeenDisputed() {
        assertInstanceOf(Transition.Illegal.class,
                PaymentIntentStateMachine.next(PiState.DISPUTED, PiAction.DISPUTE_WON, PiState.PROCESSING));
        assertInstanceOf(Transition.Illegal.class,
                PaymentIntentStateMachine.next(PiState.DISPUTED, PiAction.DISPUTE_WON, null));
        assertFalse(PaymentIntentStateMachine.canRestoreAfterDispute(PiState.REFUNDED));
        assertTrue(PaymentIntentStateMachine.canRestoreAfterDispute(PiState.SUCCEEDED));
    }

    @Test
    void disputeLostIsTerminal() {
        assertEquals(new Transition.Allowed(PiState.DISPUTE_LOST),
                next(PiState.DISPUTED, PiAction.DISPUTE_LOST));
        assertTrue(PiState.DISPUTE_LOST.terminal());
        assertTrue(PaymentIntentStateMachine.allowedActions(PiState.DISPUTE_LOST).isEmpty());
        for (PiAction action : PiAction.values()) {
            assertInstanceOf(Transition.Illegal.class, next(PiState.DISPUTE_LOST, action),
                    () -> "dispute_lost must be terminal, but " + action + " was allowed");
        }
    }

    @Test
    void terminalStatesAllowNothing() {
        for (PiState state : new PiState[] {PiState.FAILED, PiState.CANCELED, PiState.REFUNDED, PiState.DISPUTE_LOST}) {
            assertTrue(state.terminal(), () -> state + " should be terminal");
            assertTrue(PaymentIntentStateMachine.allowedActions(state).isEmpty());
        }
        for (PiState state : new PiState[] {PiState.REQUIRES_PAYMENT_METHOD, PiState.PROCESSING, PiState.SUCCEEDED,
                PiState.PARTIALLY_REFUNDED, PiState.DISPUTED}) {
            assertFalse(state.terminal(), () -> state + " should not be terminal");
        }
    }

    @Test
    void wireNamesMatchTheApiAndTheDatabase() {
        assertEquals("requires_payment_method", PiState.REQUIRES_PAYMENT_METHOD.wireName());
        assertEquals("dispute_lost", PiState.DISPUTE_LOST.wireName());
        assertEquals(PiState.PARTIALLY_REFUNDED, PiState.fromWire("partially_refunded").orElseThrow());
        assertTrue(PiState.fromWire("not_a_state").isEmpty());
        assertEquals(PiAction.DISPUTE_OPENED, PiAction.fromWire("dispute_opened").orElseThrow());
        assertTrue(PiAction.fromWire("not_an_action").isEmpty());
    }

    @Test
    void unknownValuesAreRejected() {
        assertThrows(NullPointerException.class, () -> next(null, PiAction.CONFIRM));
        assertThrows(NullPointerException.class, () -> next(PiState.PROCESSING, null));
    }

    private static Transition next(PiState state, PiAction action) {
        return PaymentIntentStateMachine.next(state, action);
    }
}
