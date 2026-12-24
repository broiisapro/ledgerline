package dev.ledgerline.api.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** Every money request status with every action, written out so a changed cell fails by name. */
class MoneyRequestStateMachineTest {

    private static final String TABLE = """
            status,    accept,   decline,  expire,  cancel
            requested, accepted, declined, expired, cancelled
            accepted,  -,        -,        -,       -
            declined,  -,        -,        -,       -
            expired,   -,        -,        -,       -
            cancelled, -,        -,        -,       -
            """;

    @ParameterizedTest
    @CsvSource(textBlock = TABLE, useHeadersInDisplayName = true, nullValues = "-")
    void everyStatusAnswersEveryAction(String status, String accept, String decline, String expire, String cancel) {
        MoneyRequestStatus from = MoneyRequestStatus.fromWire(status).orElseThrow();

        assertThat(next(from, MoneyRequestAction.ACCEPT)).isEqualTo(accept);
        assertThat(next(from, MoneyRequestAction.DECLINE)).isEqualTo(decline);
        assertThat(next(from, MoneyRequestAction.EXPIRE)).isEqualTo(expire);
        assertThat(next(from, MoneyRequestAction.CANCEL)).isEqualTo(cancel);
    }

    @Test
    void theTableAboveCoversEveryStatusAndAction() {
        String[] lines = TABLE.strip().split("\n");

        assertThat(lines[0].split(",")).hasSize(1 + MoneyRequestAction.values().length);
        assertThat(lines).hasSize(1 + MoneyRequestStatus.values().length);
        for (MoneyRequestStatus status : MoneyRequestStatus.values()) {
            assertThat(TABLE).containsOnlyOnce("\n" + status.wireName() + ",");
        }
    }

    @ParameterizedTest
    @EnumSource(MoneyRequestStatus.class)
    void onlyAnOpenRequestAllowsAnything(MoneyRequestStatus status) {
        if (status == MoneyRequestStatus.REQUESTED) {
            assertThat(status.terminal()).isFalse();
            assertThat(MoneyRequestStateMachine.allowedActions(status)).containsExactly(MoneyRequestAction.values());
        } else {
            assertThat(status.terminal()).isTrue();
            assertThat(MoneyRequestStateMachine.allowedActions(status)).isEmpty();
        }
    }

    @Test
    void unknownValuesAreNotGuessed() {
        assertThat(MoneyRequestStatus.fromWire("canceled")).isEmpty();
        assertThat(MoneyRequestStatus.fromWire("REQUESTED")).isEmpty();
        assertThat(MoneyRequestStatus.fromWire(null)).isEmpty();
        assertThatThrownBy(() -> MoneyRequestStateMachine.next(null, MoneyRequestAction.ACCEPT))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> MoneyRequestStateMachine.next(MoneyRequestStatus.REQUESTED, null))
                .isInstanceOf(NullPointerException.class);
    }

    private static String next(MoneyRequestStatus status, MoneyRequestAction action) {
        Optional<MoneyRequestStatus> next = MoneyRequestStateMachine.next(status, action);
        return next.map(MoneyRequestStatus::wireName).orElse(null);
    }
}
