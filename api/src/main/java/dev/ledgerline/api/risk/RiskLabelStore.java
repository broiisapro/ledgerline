package dev.ledgerline.api.risk;

import static dev.ledgerline.db.jooq.Tables.RISK_LABELS;

import dev.ledgerline.sim.fraud.FraudLabel;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

/** The {@code risk_labels} table: what simulated payments really were. */
@Component
public class RiskLabelStore {

    private final DSLContext dsl;

    public RiskLabelStore(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    public void save(String intentId, FraudLabel label, Instant createdAt) {
        dsl.insertInto(RISK_LABELS)
                .set(RISK_LABELS.INTENT_ID, intentId)
                .set(RISK_LABELS.LABEL, label.wireName())
                .set(RISK_LABELS.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
                .execute();
    }
}
