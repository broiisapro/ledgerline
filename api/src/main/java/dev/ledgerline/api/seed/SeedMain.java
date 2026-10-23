package dev.ledgerline.api.seed;

import dev.ledgerline.api.LedgerlineApplication;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The seed's entry point, used by the compose {@code seed} service (decision FR-1.31). It starts the
 * normal API application context so the seed can use {@code MerchantProvisioner} and the API key
 * service, runs one seed mode, then closes the context and exits with that mode's status.
 *
 * <p>Run it inside the API image with the Boot properties launcher:
 * {@code java -Dloader.main=dev.ledgerline.api.seed.SeedMain -cp /app/app.jar
 * org.springframework.boot.loader.launch.PropertiesLauncher}. The compose service sets
 * {@code SERVER_PORT=0} and the worker flags, so this extra context serves nothing and leaves the
 * running API's workers alone.
 */
public final class SeedMain {

    private static final Logger LOG = LoggerFactory.getLogger(SeedMain.class);

    private SeedMain() {
    }

    public static void main(String[] args) {
        ConfigurableApplicationContext context = new SpringApplication(LedgerlineApplication.class).run(args);
        int code;
        try {
            code = context.getBean(SeedRunner.class).run();
        } catch (RuntimeException failure) {
            LOG.error("the seed did not start: is ledgerline.seed.mode set?", failure);
            System.err.println("SEED ERROR: " + failure.getMessage());
            code = 2;
        }
        final int exitCode = code;
        System.exit(SpringApplication.exit(context, () -> exitCode));    }
}
