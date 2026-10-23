package dev.ledgerline.api.web.demo;

import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;

/**
 * The public origin of the demo service (issue #158). The hosted demo sets
 * {@code LEDGERLINE_PUBLIC_BASE_URL} to its own HTTPS origin (Render's service URL), so the endpoint
 * it registers is reachable through the same edge a browser uses. A local compose stack or a test
 * leaves it unset, and the API derives {@code http://localhost:<port>} from the server it is
 * actually running: the embedded sink lives in this process, so the self-call never leaves it.
 *
 * <p>MockMvc contexts have no listening server; there the configured {@code server.port} (8080 by
 * default) is the best available answer, and the registered URL is never fetched.
 */
final class DemoPublicBaseUrl {

    static final String SINK_PATH = "/demo/webhook-sink";

    private final String configured;
    private final ApplicationContext context;

    DemoPublicBaseUrl(String configured, ApplicationContext context) {
        this.configured = configured == null ? "" : configured.trim();
        this.context = context;
    }

    /** The origin without a trailing slash; callers append {@link #SINK_PATH} themselves. */
    String origin() {
        if (!configured.isEmpty()) {
            return stripTrailingSlash(configured);
        }
        if (context instanceof WebServerApplicationContext web && web.getWebServer() != null) {
            return "http://localhost:" + web.getWebServer().getPort();
        }
        return "http://localhost:" + context.getEnvironment().getProperty("server.port", "8080");
    }

    /** The URL an epoch's webhook endpoint registers. */
    String sinkUrl() {
        return origin() + SINK_PATH;
    }

    private static String stripTrailingSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}
