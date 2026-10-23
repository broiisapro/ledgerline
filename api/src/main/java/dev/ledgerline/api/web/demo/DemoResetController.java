package dev.ledgerline.api.web.demo;

import dev.ledgerline.api.auth.MerchantPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /sim-control/demo/reset} (PRD section 14, issue #133): a session-only, CSRF-protected
 * rotation of the demo merchant epoch. The other {@code /sim-control/*} operations live in
 * {@code web.sim}; this one is here so the reset (and its epoch bookkeeping) has its own classes
 * and does not collide with the simulator's clock, settlement and fault work.
 *
 * <p>After the rotation the current dashboard session is switched to the new epoch's merchant and
 * user, so the operator stays signed in and sees the freshly seeded data on the next load. No
 * journal row is touched: the old epoch keeps its entries and only the demo login moves.
 */
@RestController
@RequestMapping("/sim-control/demo")
@ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
class DemoResetController {

    private final DemoEpochService epochs;
    private final SecurityContextRepository sessions;

    DemoResetController(DemoEpochService epochs, SecurityContextRepository sessions) {
        this.epochs = epochs;
        this.sessions = sessions;
    }

    /** Rotates the epoch, reseeds it and answers the contract's {@code DemoResetResult}. */
    @PostMapping("/reset")
    DemoResetResult reset(HttpServletRequest request, HttpServletResponse response) {
        DemoEpochService.ResetResult result = epochs.reset();
        switchSession(result, request, response);
        return new DemoResetResult(
                result.merchantId().value(),
                result.previousMerchantId() == null ? null : result.previousMerchantId().value(),
                result.email(),
                result.seededPaymentIntents());
    }

    /**
     * Keeps the operator signed in as the new demo user. The API version of the request is carried
     * over so an older pinned representation keeps rendering the same way after a reset.
     */
    private void switchSession(DemoEpochService.ResetResult result, HttpServletRequest request,
            HttpServletResponse response) {
        Authentication current = SecurityContextHolder.getContext().getAuthentication();
        if (current == null || !(current.getPrincipal() instanceof MerchantPrincipal previous)) {
            return;
        }
        MerchantPrincipal principal = new MerchantPrincipal(result.merchantId(), previous.apiVersion(),
                result.userId());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null,
                current.getAuthorities()));
        SecurityContextHolder.setContext(context);
        sessions.saveContext(context, request, response);
    }

    /** The contract's {@code DemoResetResult}. */
    record DemoResetResult(String merchantId, String previousMerchantId, String email, int seededPaymentIntents) {
    }
}
