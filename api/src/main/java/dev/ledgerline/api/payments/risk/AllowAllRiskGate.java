package dev.ledgerline.api.payments.risk;

import java.util.List;

/** Allows every payment. In use until another {@link RiskGate} exists. */
public class AllowAllRiskGate implements RiskGate {

    private static final RiskVerdict ALLOW = new RiskVerdict(RiskVerdict.Action.ALLOW, 0, List.of(), null);

    @Override
    public RiskVerdict assess(PaymentContext context) {
        return ALLOW;
    }
}
