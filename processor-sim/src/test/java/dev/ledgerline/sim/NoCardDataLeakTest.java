package dev.ledgerline.sim;

import static dev.ledgerline.core.CurrencyCode.CAD;
import static dev.ledgerline.sim.EngineFixtures.SEED;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.ledgerline.sim.ProcessorEngine.ChargeRequest;
import dev.ledgerline.sim.ProcessorEngine.RefundRequest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * FR-1.11 and the compliance boundary: a PAN or CVC that reaches the engine is reduced immediately
 * and never stored, never returned and never logged. The test captures every log event and every
 * piece of state the engine can hand back.
 */
class NoCardDataLeakTest {

    private static final String PAN = "4242424242424242";
    private static final String UNKNOWN_PAN = "5555555555554444";
    private static final String CVC = "931";

    @Test
    void noPanOrCvcAppearsInEngineStateOrLogLines() {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try {
            SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED));

            ProcessorEngine.Result charge = engine.charge(
                    ChargeRequest.of("with-pan", 5_000, CAD, PAN + "|12|2028|" + CVC));
            engine.refund(RefundRequest.of("refund", charge.processorRef(), 100, CAD));
            engine.charge(ChargeRequest.of("unknown-pan", 5_000, CAD, UNKNOWN_PAN + "|01|2030|123"));

            List<String> state = List.of(
                    charge.toString(),
                    engine.lookup("with-pan").orElseThrow().toString(),
                    engine.lookup("refund").orElseThrow().toString(),
                    engine.chargeByRef(charge.processorRef()).orElseThrow().toString(),
                    engine.chargeByIdempotencyKey("with-pan").orElseThrow().toString(),
                    engine.chargeByIdempotencyKey("unknown-pan").orElseThrow().toString(),
                    engine.faults().toString());

            assertThat(state).allSatisfy(value -> assertThat(value)
                    .doesNotContain(PAN)
                    .doesNotContain(UNKNOWN_PAN)
                    .doesNotContain(CVC));
            assertThat(appender.list).allSatisfy(event -> assertThat(event.getFormattedMessage())
                    .doesNotContain(PAN)
                    .doesNotContain(UNKNOWN_PAN)
                    .doesNotContain(CVC));
        } finally {
            root.detachAppender(appender);
        }
    }

    @Test
    void theStoredCardSummaryHasExactlyTheReducedFields() {
        SimulatedProcessorEngine engine = EngineFixtures.engine(FaultInjection.clean(SEED));
        ProcessorEngine.Result result = engine.charge(
                ChargeRequest.of("reduced", 5_000, CAD, PAN + "|12|2028|" + CVC));

        ProcessorEngine.CardSummary card = engine.chargeByRef(result.processorRef()).orElseThrow().card();

        assertThat(card.brand()).isEqualTo("visa");
        assertThat(card.last4()).isEqualTo("4242");
        assertThat(card.expMonth()).isEqualTo(12);
        assertThat(card.expYear()).isEqualTo(2028);
    }
}
