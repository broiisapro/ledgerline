package dev.ledgerline.api.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Serves the bundled dashboard's client-side routes (decision K6): the API jar carries the
 * dashboard's {@code index.html} and assets under {@code classpath:/static}, and a GET whose path
 * looks like a SPA route is forwarded to {@code /index.html} so the router can resolve it in the
 * browser.
 *
 * <p>The fallback deliberately stays out of the API's way:
 *
 * <ul>
 *   <li>The reserved first segments ({@code /v1}, {@code /auth}, {@code /docs}, {@code /actuator},
 *       {@code /sim-control}, {@code /error}, {@code /openapi}) never match these mappings, so an
 *       unimplemented {@code /v1} path keeps answering its problem+json document (the
 *       {@link NotImplementedController} fallback) instead of being swallowed into a 200 HTML
 *       page.
 *   <li>Segments containing a dot never match, so assets are served from the jar by Spring's static
 *       resource handling and a missing file answers {@code 404}.
 *   <li>Client-side routes are matched up to three segments deep, which covers every route the
 *       dashboard registers ({@code /payments}, {@code /payments/{id}}, ...); a deeper path is a
 *       {@code 404}, not a silent HTML response.
 * </ul>
 */
@Controller
public class SpaFallbackController {

    /** First-segment patterns the SPA fallback must never take over. */
    private static final String NOT_RESERVED =
            "(?!v1$|auth$|docs$|actuator$|sim-control$|error$|openapi)";

    /** A client-side route segment: no dot, so files never match this controller. */
    private static final String SEGMENT = NOT_RESERVED + "[^.]*";

    @GetMapping({"/", "/{a:" + SEGMENT + "}", "/{a:" + SEGMENT + "}/{b:[^.]*}",
            "/{a:" + SEGMENT + "}/{b:[^.]*}/{c:[^.]*}"})
    public String dashboardRoute() {
        return "forward:/index.html";
    }
}
