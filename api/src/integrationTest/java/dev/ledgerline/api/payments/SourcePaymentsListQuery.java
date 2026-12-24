package dev.ledgerline.api.payments;

import org.jooq.DSLContext;
import org.springframework.context.ApplicationContext;

/** The query on the source table, also for a test whose context has replaced it. */
public final class SourcePaymentsListQuery {

    private SourcePaymentsListQuery() {
    }

    public static PaymentsListQuery from(ApplicationContext context) {
        return new DefaultPaymentsListQuery(context.getBean(DSLContext.class), context.getBean(PaymentIntents.class),
                context.getBean(PaymentIntentRows.class));
    }
}
