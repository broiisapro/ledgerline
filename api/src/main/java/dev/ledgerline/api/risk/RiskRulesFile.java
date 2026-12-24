package dev.ledgerline.api.risk;

import java.util.Objects;

/** The active rules, together with the text they were read from. */
public record RiskRulesFile(String yaml, RiskRules rules) {

    public RiskRulesFile {
        Objects.requireNonNull(yaml, "yaml");
        Objects.requireNonNull(rules, "rules");
    }
}
