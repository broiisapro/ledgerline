package dev.ledgerline.api.web.sim;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.auth.NotFoundException;
import dev.ledgerline.api.rails.MoneyRequest;
import dev.ledgerline.api.rails.MoneyRequestException;
import dev.ledgerline.api.rails.MoneyRequestStatus;
import dev.ledgerline.api.rails.MoneyRequests;
import dev.ledgerline.api.rails.SimulatedPayer;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Demo mode's payer: answers one of the signed-in merchant's money requests on the simulated rail.
 * The money request itself changes when the worker next asks the rail, as it would for a real payer.
 */
@RestController
@RequestMapping("/sim-control/rail/requests")
@ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
class SimRailController {

    private final MoneyRequests requests;
    private final SimulatedPayer payer;
    private final CurrentMerchant currentMerchant;

    SimRailController(MoneyRequests requests, SimulatedPayer payer, CurrentMerchant currentMerchant) {
        this.requests = requests;
        this.payer = payer;
        this.currentMerchant = currentMerchant;
    }

    @PostMapping("/{id}/accept")
    SimRailRequest accept(@PathVariable String id) {
        return answer(id, payer::accept);
    }

    @PostMapping("/{id}/decline")
    SimRailRequest decline(@PathVariable String id) {
        return answer(id, payer::decline);
    }

    private SimRailRequest answer(String id, Function<String, Optional<SimulatedPayer.Answer>> payerAction) {
        MoneyRequest request = requests.require(currentMerchant.require(), id);
        String railRef = request.railRef().orElseThrow(MoneyRequestException::notOnTheRailYet);
        SimulatedPayer.Answer answer = payerAction.apply(railRef)
                .orElseThrow(() -> new NotFoundException("The rail has no money request " + railRef + "."));
        MoneyRequestStatus status = MoneyRequestStatus.valueOf(answer.status().state().name());
        if (!answer.applied()) {
            throw MoneyRequestException.notAllowedIn(status);
        }
        return new SimRailRequest(id, railRef, status.wireName(), answer.status().declineCode());
    }

    /** The contract's {@code SimRailRequest}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record SimRailRequest(String moneyRequestId, String railRef, String status, String declineCode) {
    }
}
