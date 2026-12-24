package dev.ledgerline.api.readmodels;

import dev.ledgerline.api.LedgerlineApplication;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Rebuilds the read models from the first message, while the API keeps running. Without arguments it
 * rebuilds all of them, otherwise the ones named, for example {@code payments_list}.
 *
 * <p>Run it inside the API image with the Boot properties launcher:
 * {@code java -Dloader.main=dev.ledgerline.api.readmodels.ReadModelRebuildMain -cp /app/app.jar
 * org.springframework.boot.loader.launch.PropertiesLauncher}.
 */
public final class ReadModelRebuildMain {

    /** This process only rebuilds: it serves nothing and leaves the workers to the API. */
    private static final List<String> NOTHING_ELSE = List.of(
            "--server.port=0",
            "--ledgerline.readmodels.enabled=false",
            "--ledgerline.outbox.relay.enabled=false",
            "--ledgerline.webhooks.dispatcher.enabled=false",
            "--ledgerline.payments.recovery.enabled=false",
            "--ledgerline.recon.scheduler.enabled=false",
            "--ledgerline.payouts.scheduler.enabled=false",
            "--ledgerline.ledger.holds.expiry.enabled=false",
            "--ledgerline.processor.events.enabled=false");

    private ReadModelRebuildMain() {
    }

    public static void main(String[] names) {
        ConfigurableApplicationContext context = new SpringApplication(LedgerlineApplication.class)
                .run(NOTHING_ELSE.toArray(String[]::new));
        int exitCode = rebuild(context, List.of(names));
        System.exit(SpringApplication.exit(context, () -> exitCode));
    }

    static int rebuild(ApplicationContext context, List<String> names) {
        List<ReadModel> models = context.getBeanProvider(ReadModel.class).orderedStream().toList();
        List<String> unknown = new ArrayList<>(names);
        unknown.removeAll(models.stream().map(ReadModel::consumer).toList());
        if (!unknown.isEmpty()) {
            System.err.println("REBUILD ERROR: no read model " + String.join(", ", unknown));
            return 2;
        }
        int exitCode = 0;
        for (ReadModel model : models) {
            if (names.isEmpty() || names.contains(model.consumer())) {
                try {
                    int events = context.getBean(ReadModelRebuild.class).rebuild(model);
                    System.out.println("REBUILD OK: " + model.consumer() + " from " + events + " events");
                } catch (RuntimeException failure) {
                    System.err.println("REBUILD ERROR: " + model.consumer() + ": " + failure.getMessage());
                    exitCode = 1;
                }
            }
        }
        return exitCode;
    }
}
