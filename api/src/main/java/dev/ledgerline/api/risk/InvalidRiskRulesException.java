package dev.ledgerline.api.risk;

import java.util.List;

/**
 * A rules file that cannot be used. It carries every problem found, not only the first, so a person
 * editing rules fixes them in one go.
 */
public class InvalidRiskRulesException extends RuntimeException {

    private final transient List<String> problems;

    public InvalidRiskRulesException(List<String> problems) {
        super("invalid risk rules: " + String.join("; ", problems));
        this.problems = List.copyOf(problems);
    }

    /** One sentence per problem, each starting with the path of the value it is about. */
    public List<String> problems() {
        return problems;
    }
}
