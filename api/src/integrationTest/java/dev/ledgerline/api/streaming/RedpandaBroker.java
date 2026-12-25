package dev.ledgerline.api.streaming;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * The broker of {@code compose.yaml} for one test, with the same image.
 *
 * <p>Two settings undo a part of the {@code dev-container} mode. That mode confirms a message while
 * it is still in memory only, even for {@code acks=all}, so a killed broker loses confirmed messages
 * and no producer can prevent it.
 *
 * <p>Its host port is picked at random but stays the same when the container restarts, because the
 * broker tells its clients the address to come back to.
 */
final class RedpandaBroker implements AutoCloseable {

    private static final int KAFKA = 19092;

    private final int port = freePort();
    private final GenericContainer<?> container;

    RedpandaBroker() {
        container = new GenericContainer<>(DockerImageName.parse(image()))
                .withCommand("redpanda", "start", "--mode=dev-container", "--smp=1", "--memory=512M",
                        "--unsafe-bypass-fsync=false", "--set", "redpanda.write_caching_default=disabled",
                        "--kafka-addr=external://0.0.0.0:" + KAFKA,
                        "--advertise-kafka-addr=external://localhost:" + port)
                .withExposedPorts(KAFKA)
                .waitingFor(Wait.forSuccessfulCommand("rpk cluster health | grep -Eq 'Healthy:.+true'")
                        .withStartupTimeout(Duration.ofMinutes(2)));
        container.setPortBindings(List.of(port + ":" + KAFKA));
    }

    RedpandaBroker start() {
        container.start();
        return this;
    }

    String bootstrapServers() {
        return "localhost:" + port;
    }

    /** SIGKILL: nothing is flushed and nobody is told. */
    void kill() {
        container.getDockerClient().killContainerCmd(container.getContainerId()).exec();
    }

    /** Starts the killed broker with the data it had, and waits until it answers. */
    void restart() throws InterruptedException {
        container.getDockerClient().startContainerCmd(container.getContainerId()).exec();
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (true) {
            try (Admin admin = Admin.create(Map.of(
                    AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers(),
                    AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 2_000,
                    AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 3_000))) {
                admin.listTopics().names().get();
                return;
            } catch (java.util.concurrent.ExecutionException unavailable) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("the broker did not come back", unavailable);
                }
                Thread.sleep(200);
            }
        }
    }

    /** The broker stops answering while its connections stay open, as on a host that hangs. */
    void freeze() {
        container.getDockerClient().pauseContainerCmd(container.getContainerId()).exec();
    }

    void thaw() {
        container.getDockerClient().unpauseContainerCmd(container.getContainerId()).exec();
    }

    @Override
    public void close() {
        container.stop();
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException failure) {
            throw new IllegalStateException("no free port", failure);
        }
    }

    /** The pinned image, read from the compose file so that the two can't drift apart. */
    private static String image() {
        Path repository = Path.of(System.getProperty("ledgerline.roles.script"))
                .getParent().getParent().getParent().getParent();
        try {
            Matcher image = Pattern.compile("image: (redpandadata/redpanda:\\S+)")
                    .matcher(Files.readString(repository.resolve("compose.yaml")));
            if (!image.find()) {
                throw new IllegalStateException("compose.yaml names no broker image");
            }
            return image.group(1);
        } catch (IOException failure) {
            throw new IllegalStateException("compose.yaml could not be read", failure);
        }
    }
}
