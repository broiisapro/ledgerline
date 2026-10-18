package dev.ledgerline.api.support;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.slf4j.LoggerFactory;

/**
 * Captures every log line emitted during a test, for suites that must prove something never
 * reaches the logs (FR-1.30). Register it as a JUnit extension:
 *
 * <pre>{@code
 * class NoSecretsInLogsIT extends PostgresIT {
 *
 *     @RegisterExtension
 *     final LogCapture logs = new LogCapture();
 *
 *     @Test
 *     void nothingSecretIsLogged() throws Exception {
 *         // ... run the requests under test ...
 *         assertFalse(logs.text().contains(secret));
 *     }
 * }
 * }</pre>
 *
 * <p>Each captured line is the formatted message plus the logging context (MDC) pairs, which is
 * what the structured JSON encoder turns into members of a line — so a secret hidden in MDC is
 * caught too. The appender is attached to the root logger for the duration of one test and
 * detached afterwards, so parallel suites never see each other's lines.
 */
public class LogCapture implements BeforeEachCallback, AfterEachCallback {

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @Override
    public void beforeEach(ExtensionContext context) {
        appender.list.clear();
        appender.start();
        rootLogger().addAppender(appender);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        rootLogger().detachAppender(appender);
        appender.stop();
    }

    /** Every captured line: {@code message} followed by its logging context. */
    public List<String> lines() {
        return appender.list.stream()
                .map(event -> event.getFormattedMessage() + " " + event.getMDCPropertyMap())
                .toList();
    }

    /** All captured lines as one string, for {@code contains} assertions. */
    public String text() {
        return String.join("\n", lines());
    }

    /** The logging context of every captured line, for asserting on MDC values alone. */
    public List<Map<String, String>> contexts() {
        return appender.list.stream().map(ILoggingEvent::getMDCPropertyMap).toList();
    }

    private static Logger rootLogger() {
        return (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    }
}
