package dev.ledgerline.api.web;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the committed design-first contract at {@code /openapi.yaml} (FR-1.30).
 *
 * <p>The file is the repository's single copy, packaged from {@code openapi/ledgerline.yaml} by
 * the {@code processResources} task at build time — there is no second copy under {@code api/} to
 * drift. Swagger UI at {@code /docs} points at this URL, and the dashboard's generated types come
 * from the same file.
 */
@RestController
public class OpenApiController {

    static final String SPEC_RESOURCE = "openapi/ledgerline.yaml";

    @GetMapping(value = "/openapi.yaml", produces = MediaType.APPLICATION_YAML_VALUE)
    public Resource openapi() {
        Resource spec = new ClassPathResource(SPEC_RESOURCE);
        if (!spec.exists()) {
            throw new IllegalStateException(SPEC_RESOURCE + " is not packaged; check processResources");
        }
        return spec;
    }
}
