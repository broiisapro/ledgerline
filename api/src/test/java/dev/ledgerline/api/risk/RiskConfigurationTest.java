package dev.ledgerline.api.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.payments.risk.AllowAllRiskGate;
import dev.ledgerline.api.payments.risk.RiskDecisions;
import dev.ledgerline.api.payments.risk.RiskDefaults;
import dev.ledgerline.api.payments.risk.RiskGate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/** Which gate stands in front of the payments, with the application's own configuration files. */
class RiskConfigurationTest {

    private final ApplicationContextRunner application = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withBean(RiskFeatureReader.class, () -> mock(RiskFeatureReader.class))
            .withBean(RiskDecisionStore.class, () -> mock(RiskDecisionStore.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
            .withBean(IdGenerator.class, () -> mock(IdGenerator.class))
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(PaymentDefaults.class, RiskConfiguration.class);

    @Test
    void paymentsAreCheckedUnlessItIsSwitchedOff() {
        application.run(context -> {
            assertInstanceOf(RiskEngine.class, context.getBean(RiskGate.class));
            assertInstanceOf(StoredRiskDecisions.class, context.getBean(RiskDecisions.class));
            assertEquals(RiskFixtures.shippedRules(), context.getBean(RiskRulesFile.class).rules());
        });
    }

    @Test
    void switchedOffEveryPaymentIsAllowedAndOldDecisionsStayVisible() {
        application.withPropertyValues("LEDGERLINE_RISK_ENABLED=off").run(context -> {
            assertInstanceOf(AllowAllRiskGate.class, context.getBean(RiskGate.class));
            assertInstanceOf(StoredRiskDecisions.class, context.getBean(RiskDecisions.class));
        });
    }

    @Test
    void anotherGateTakesTheEnginesPlace() {
        RiskGate other = new AllowAllRiskGate();
        application.withBean("otherGate", RiskGate.class, () -> other)
                .run(context -> assertSame(other, context.getBean(RiskGate.class)));
    }

    @Test
    void theRulesCanComeFromAnotherFile(@TempDir Path folder) throws Exception {
        String shipped = Files.readString(Path.of("src/main/resources/risk/rules.yaml"));
        Path file = Files.writeString(folder.resolve("rules.yaml"),
                shipped.replaceFirst("version: \"[^\"]+\"", "version: \"mine\""));

        application.withPropertyValues("LEDGERLINE_RISK_RULES=" + file.toUri())
                .run(context -> assertEquals("mine", context.getBean(RiskRulesFile.class).rules().version()));
    }

    @Test
    void aBrokenRulesFileStopsTheStartAndSaysWhy(@TempDir Path folder) throws Exception {
        Path file = Files.writeString(folder.resolve("rules.yaml"), "version: \"broken\"\n");

        application.withPropertyValues("LEDGERLINE_RISK_ENABLED=off", "LEDGERLINE_RISK_RULES=" + file.toUri())
                .run(context -> {
                    Throwable cause = context.getStartupFailure();
                    while (cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    assertTrue(cause instanceof InvalidRiskRulesException
                            && cause.getMessage().contains("rules"), cause.toString());
                });
    }

    /** The defaults, brought in the way the payments module does it. */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(RiskDefaults.class)
    static class PaymentDefaults {
    }
}
