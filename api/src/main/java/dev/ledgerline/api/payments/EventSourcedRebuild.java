package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;

import dev.ledgerline.api.LedgerlineApplication;
import dev.ledgerline.api.ledger.MerchantLedgers;
import java.util.ArrayList;
import java.util.List;
import org.jooq.Condition;
import org.jooq.impl.DSL;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Replays the events of every payment and compares the result with its {@code payment_intents} row,
 * while the API keeps running. With {@code --merchant=mch_…} it looks at one merchant only.
 *
 * <p>It only reports the rows that differ. With {@code --write} it also sets them to what the events
 * give. Read the report first: a change that has no event is lost that way.
 *
 * <p>Exit codes: 0 when every row is right in the end, 1 when some are not, 2 for a wrong argument.
 *
 * <p>Run it inside the API image with the Boot properties launcher:
 * {@code java -Dloader.main=dev.ledgerline.api.payments.EventSourcedRebuild -cp /app/app.jar
 * org.springframework.boot.loader.launch.PropertiesLauncher}.
 */
public final class EventSourcedRebuild {

    private static final int BATCH = 500;
    private static final String MERCHANT = "--merchant=";

    /** This process only rebuilds: it serves nothing and leaves the workers to the API. */
    private static final List<String> NOTHING_ELSE = List.of(
            "--server.port=0",
            "--ledgerline.outbox.relay.enabled=false",
            "--ledgerline.webhooks.dispatcher.enabled=false",
            "--ledgerline.payments.recovery.enabled=false",
            "--ledgerline.recon.scheduler.enabled=false",
            "--ledgerline.payouts.scheduler.enabled=false",
            "--ledgerline.ledger.holds.expiry.enabled=false",
            "--ledgerline.processor.events.enabled=false",
            "--ledgerline.rail.worker.enabled=false",
            "--ledgerline.readmodels.enabled=false");

    private EventSourcedRebuild() {
    }

    public static void main(String[] arguments) {
        ConfigurableApplicationContext context = new SpringApplication(LedgerlineApplication.class)
                .run(NOTHING_ELSE.toArray(String[]::new));
        int exitCode = run(context, List.of(arguments));
        System.exit(SpringApplication.exit(context, () -> exitCode));
    }

    static int run(ApplicationContext context, List<String> arguments) {
        boolean write = false;
        Condition payments = DSL.noCondition();
        for (String argument : arguments) {
            if (argument.equals("--write")) {
                write = true;
            } else if (argument.startsWith(MERCHANT)) {
                payments = PAYMENT_INTENTS.MERCHANT_ID.eq(argument.substring(MERCHANT.length()));
            } else {
                System.err.println("REBUILD ERROR: unknown argument " + argument);
                return 2;
            }
        }
        PaymentEvents.Replayed found = replay(context, payments, write);
        found.different().forEach(payment -> System.err.println("DIFFERENT: " + payment));
        found.withoutEvents().forEach(id -> System.err.println("NO EVENTS: " + id));
        boolean right = found.withoutEvents().isEmpty() && (write || found.different().isEmpty());
        String summary = "%d payments replayed, %d %s, %d without events".formatted(found.payments(),
                found.different().size(), write ? "rows rebuilt" : "rows differ", found.withoutEvents().size());
        System.out.println((right ? "REBUILD OK: " : "REBUILD ERROR: ") + summary);
        return right ? 0 : 1;
    }

    /** One transaction per batch, so that only a few payments are locked, and not for long. */
    private static PaymentEvents.Replayed replay(ApplicationContext context, Condition payments, boolean write) {
        PaymentEvents events = context.getBean(PaymentEvents.class);
        MerchantLedgers transactions = context.getBean(MerchantLedgers.class);
        List<String> different = new ArrayList<>();
        List<String> withoutEvents = new ArrayList<>();
        int total = 0;
        String last = "";
        while (true) {
            String after = last;
            PaymentEvents.Replayed batch = transactions.inRetryingTransaction(
                    () -> events.replayAfter(after, payments, BATCH, write));
            total += batch.payments();
            different.addAll(batch.different());
            withoutEvents.addAll(batch.withoutEvents());
            if (batch.payments() < BATCH) {
                return new PaymentEvents.Replayed(total, batch.lastId(), different, withoutEvents);
            }
            last = batch.lastId();
        }
    }
}
