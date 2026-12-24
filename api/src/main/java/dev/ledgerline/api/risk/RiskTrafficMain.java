package dev.ledgerline.api.risk;

import dev.ledgerline.api.LedgerlineApplication;
import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.MerchantProvisioner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.ObjectMapper;

/**
 * Sends labelled traffic to a running API in demo mode and prints one line with what it left behind,
 * among it the new merchant's test key. It runs from the API image like the demo seed, whose compose
 * service has every setting it needs:
 *
 * <pre>
 * docker compose run --rm --no-deps -T --entrypoint java seed \
 *     -Dloader.main=dev.ledgerline.api.risk.RiskTrafficMain -cp /app/app.jar \
 *     org.springframework.boot.loader.launch.PropertiesLauncher
 * </pre>
 *
 * {@code LEDGERLINE_RISK_TRAFFIC_SEED} and {@code LEDGERLINE_RISK_TRAFFIC_ROUNDS} choose the traffic.
 */
public final class RiskTrafficMain {

    private static final Logger LOG = LoggerFactory.getLogger(RiskTrafficMain.class);

    private RiskTrafficMain() {
    }

    public static void main(String[] args) {
        ConfigurableApplicationContext context = new SpringApplication(LedgerlineApplication.class).run(args);
        int code = 0;
        try {
            RiskProperties.Traffic settings = context.getBean(RiskProperties.class).traffic();
            RiskTraffic traffic = new RiskTraffic(settings.apiUrl(), context.getBean(MerchantProvisioner.class),
                    context.getBean(ApiKeyService.class), context.getBean(RiskLabelStore.class));
            RiskTraffic.Result result = traffic.run(settings.seed(), settings.rounds());
            System.out.println("RISK TRAFFIC RESULT: "
                    + context.getBean(ObjectMapper.class).writeValueAsString(result));
        } catch (RuntimeException failure) {
            LOG.error("the risk traffic failed", failure);
            System.err.println("RISK TRAFFIC ERROR: " + failure.getMessage());
            code = 1;
        }
        final int exitCode = code;
        System.exit(SpringApplication.exit(context, () -> exitCode));
    }
}
