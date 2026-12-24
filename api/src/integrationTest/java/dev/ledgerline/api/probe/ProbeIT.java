package dev.ledgerline.api.probe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import dev.ledgerline.api.PostgresIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
class ProbeIT {
    @SpringBootTest(properties = {"ledgerline.outbox.relay.enabled=false", "ledgerline.webhooks.dispatcher.enabled=false"})
    static class OwnListIT extends PostgresIT {
        @Value("${ledgerline.rail.worker.enabled}") String on;
        @Test void off() { assertEquals("false", on); }
    }
    @SpringBootTest(properties = {"ledgerline.rail.worker.enabled=true", "ledgerline.webhooks.dispatcher.enabled=false"})
    static class SwitchedOnIT extends PostgresIT {
        @Value("${ledgerline.rail.worker.enabled}") String on;
        @Test void on() { assertEquals("true", on); }
    }
}
