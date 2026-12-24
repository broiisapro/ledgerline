package dev.ledgerline.api.failover;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The primary, the standby and the replication link of {@code compose.failover.yaml}, for one test.
 * It uses the same images, start scripts and proxy settings, so the test covers those files too.
 */
final class FailoverDatabases implements AutoCloseable {

    static final String APP_PASSWORD = "ledgerline_app_it";
    static final String OWNER_PASSWORD = "ledgerline_owner_it";

    private static final String REPLICATION_PASSWORD = "ledgerline_replicator_it";
    private static final int POSTGRES = 5432;
    private static final int PROXY_ADMIN = 8474;

    private final Network network = Network.newNetwork();
    private final GenericContainer<?> primary;
    private final GenericContainer<?> link;
    private final GenericContainer<?> standby;

    /** @param synchronousCommit the primary's {@code synchronous_commit}: {@code on} is the real setup */
    FailoverDatabases(String synchronousCommit) {
        Path rolesScript = Path.of(System.getProperty("ledgerline.roles.script"));
        Path docker = rolesScript.getParent().getParent().getParent();
        Path failover = docker.resolve("failover");
        DockerImageName postgres = DockerImageName.parse(System.getProperty("ledgerline.postgres.image"));

        primary = new GenericContainer<>(postgres)
                .withNetwork(network)
                .withNetworkAliases("pg-primary")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "ledgerline")
                .withEnv("LEDGERLINE_DB_OWNER_PASSWORD", OWNER_PASSWORD)
                .withEnv("LEDGERLINE_DB_APP_PASSWORD", APP_PASSWORD)
                .withEnv("LEDGERLINE_DB_REPLICATION_PASSWORD", REPLICATION_PASSWORD)
                .withCopyFileToContainer(MountableFile.forHostPath(rolesScript),
                        "/docker-entrypoint-initdb.d/01-roles.sql")
                .withCopyFileToContainer(MountableFile.forHostPath(failover.resolve("primary-init.sh"), 0755),
                        "/docker-entrypoint-initdb.d/02-replication.sh")
                .withCommand("postgres", "-c", "synchronous_commit=" + synchronousCommit)
                .withExposedPorts(POSTGRES)
                // Over TCP: the temporary server that runs the init scripts listens on the socket only.
                .waitingFor(Wait.forSuccessfulCommand("pg_isready -h 127.0.0.1 -U postgres -d ledgerline"));
        link = new GenericContainer<>(DockerImageName.parse(proxyImage(docker.getParent())))
                .withNetwork(network)
                .withNetworkAliases("toxiproxy")
                .withCopyFileToContainer(MountableFile.forHostPath(failover.resolve("toxiproxy.json")),
                        "/etc/toxiproxy.json")
                .withCommand("-host=0.0.0.0", "-config=/etc/toxiproxy.json")
                .withExposedPorts(PROXY_ADMIN)
                .waitingFor(Wait.forHttp("/version").forPort(PROXY_ADMIN));
        standby = new GenericContainer<>(postgres)
                .withNetwork(network)
                .withEnv("LEDGERLINE_DB_REPLICATION_PASSWORD", REPLICATION_PASSWORD)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(failover.resolve("standby-entrypoint.sh"), 0755),
                        "/usr/local/bin/standby-entrypoint.sh")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh",
                        "/usr/local/bin/standby-entrypoint.sh"))
                .withExposedPorts(POSTGRES)
                .waitingFor(Wait.forSuccessfulCommand("psql -h 127.0.0.1 -U postgres -d ledgerline -Atc "
                        + "\"SELECT status FROM pg_stat_wal_receiver\" | grep -qx streaming"));
    }

    void start() {
        primary.start();
        link.start();
        standby.start();
    }

    /** Both servers, the primary first, as the {@code failover} profile's {@code LEDGERLINE_DB_HOSTS}. */
    String hosts() {
        return address(primary) + "," + address(standby);
    }

    /** Stops replication without stopping either server, like a broken line between two regions. */
    void cutLink() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + link.getHost() + ":"
                        + link.getMappedPort(PROXY_ADMIN) + "/proxies/replication"))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString("{\"enabled\":false}"))
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("the replication link was not cut: " + response.body());
            }
        }
    }

    /** Ends the primary with SIGKILL: no shutdown, no last flush to the standby. */
    void killPrimary() {
        primary.getDockerClient().killContainerCmd(primary.getContainerId()).exec();
    }

    void promoteStandby() throws IOException, InterruptedException {
        ExecResult result = standby.execInContainer("psql", "-h", "127.0.0.1", "-U", "postgres", "-d", "ledgerline",
                "-Atc", "SELECT pg_promote(true, 30)");
        if (result.getExitCode() != 0 || !"t".equals(result.getStdout().strip())) {
            throw new IllegalStateException("the standby was not promoted: " + result);
        }
    }

    @Override
    public void close() {
        standby.stop();
        link.stop();
        primary.stop();
        network.close();
    }

    private static String address(GenericContainer<?> server) {
        return server.getHost() + ":" + server.getMappedPort(POSTGRES);
    }

    /** The pinned proxy image, read from the compose file so that the two can't drift apart. */
    private static String proxyImage(Path repository) {
        try {
            Matcher image = Pattern.compile("image: (\\S*/toxiproxy:\\S+)")
                    .matcher(Files.readString(repository.resolve("compose.failover.yaml")));
            if (!image.find()) {
                throw new IllegalStateException("compose.failover.yaml names no toxiproxy image");
            }
            return image.group(1);
        } catch (IOException failure) {
            throw new IllegalStateException("compose.failover.yaml could not be read", failure);
        }
    }
}
