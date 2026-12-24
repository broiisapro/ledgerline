package dev.ledgerline.api.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.rails.RailClient.CancelOutcome;
import dev.ledgerline.api.rails.RailClient.CreateOutcome;
import dev.ledgerline.api.rails.RailClient.RailStatus;
import dev.ledgerline.api.rails.RailClient.State;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.SimClock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What happens when the rail fails, which the embedded rail of the flow tests can't do. */
class MoneyRequestRailTest {

    private static final Instant T0 = Instant.parse("2026-10-17T12:00:00Z");
    private static final MoneyRequest A = request("mr_a", 1);
    private static final MoneyRequest B = request("mr_b", 2);
    private static final MoneyRequest C = request("mr_c", 3);
    private static final RailStatus OPEN = new RailStatus("rail_1", State.REQUESTED, null, null);
    private static final RailStatus ACCEPTED = new RailStatus("rail_1", State.ACCEPTED, null, T0);
    private static final RailStatus CANCELLED = new RailStatus("rail_1", State.CANCELLED, null, T0);

    private final RailClient client = mock(RailClient.class);
    private final MoneyRequests requests = mock(MoneyRequests.class);
    private final MoneyRequestRail rail = new MoneyRequestRail(client, requests, SimClock.at(T0), 2);

    @BeforeEach
    void theDatabaseTakesEveryAnswer() {
        when(requests.applyNow(any(), any())).thenReturn(A);
    }

    @Test
    void aRailThatCannotBeReachedLeavesACancelUnanswered() {
        when(client.lookup(A.railKey())).thenThrow(new RailClientException("connect_error", "down", null));

        assertUnavailable();
        verify(client, never()).cancel(any());
    }

    @Test
    void aLostCancelIsSettledByAsking() {
        when(client.cancel("rail_1")).thenReturn(new CancelOutcome.Unknown("read_timeout"));
        when(client.lookup(A.railKey())).thenReturn(Optional.of(OPEN), Optional.of(CANCELLED));

        assertThat(rail.withdraw(A)).isEqualTo(CANCELLED);
    }

    @Test
    void aCancelThatNeverArrivedIsUnavailableAndNotCancelled() {
        when(client.cancel("rail_1")).thenReturn(new CancelOutcome.Unknown("connect_error"));
        when(client.lookup(A.railKey())).thenReturn(Optional.of(OPEN));

        assertUnavailable();
    }

    @Test
    void aFailedSendIsLeftToTheNextPass() {
        when(client.create(any(), eq(A.railKey()))).thenThrow(new RailClientException("connect_error", "down", null));
        assertThatCode(() -> rail.send(A)).doesNotThrowAnyException();

        when(client.create(any(), eq(B.railKey()))).thenReturn(new CreateOutcome.Unknown("read_timeout"));
        rail.send(B);

        verify(requests, never()).applyNow(any(), any());
    }

    @Test
    void aRequestTheRailRefusesToCarryIsDeclined() {
        when(client.create(any(), eq(A.railKey()))).thenReturn(new CreateOutcome.Rejected("invalid_request"));

        rail.send(A);

        verify(requests).applyNow("mr_a", new RailStatus(null, State.DECLINED, "invalid_request", T0));
    }

    @Test
    void aRequestThatFailsDoesNotStopTheOthersAndEveryRequestGetsItsTurn() {
        when(requests.open(Optional.empty(), 2)).thenReturn(List.of(A, B));
        when(requests.open(Optional.of(B), 2)).thenReturn(List.of(C));
        when(client.lookup(any())).thenReturn(Optional.of(ACCEPTED));
        when(requests.applyNow(eq("mr_a"), any())).thenThrow(new IllegalStateException("cannot be booked"));

        rail.followUp();
        rail.followUp();
        rail.followUp();

        verify(requests, times(2)).applyNow("mr_b", ACCEPTED);
        verify(requests).applyNow("mr_c", ACCEPTED);
    }

    @Test
    void aRailThatCannotBeReachedEndsThePass() {
        when(requests.open(any(), anyInt())).thenReturn(List.of(A, B));
        when(client.lookup(A.railKey())).thenThrow(new RailClientException("connect_error", "down", null));

        assertThat(rail.followUp()).isZero();

        verify(client, never()).lookup(B.railKey());
    }

    private void assertUnavailable() {
        assertThatThrownBy(() -> rail.withdraw(A)).isInstanceOfSatisfying(MoneyRequestException.class,
                failure -> assertThat(failure.kind()).isEqualTo(MoneyRequestException.Kind.RAIL_UNAVAILABLE));
    }

    private static MoneyRequest request(String id, int second) {
        Instant createdAt = T0.plusSeconds(second);
        return new MoneyRequest(id, new MerchantId("mch_" + "0".repeat(26)), "payer@example.test", 100, CurrencyCode.CAD,
                Optional.empty(), MoneyRequestStatus.REQUESTED, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), T0.plusSeconds(3_600), Optional.empty(), createdAt, createdAt);
    }
}
