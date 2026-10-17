package dev.ledgerline.api.versioning;

import tools.jackson.databind.JsonNode;

/**
 * One step of the version-transform chain (FR-1.21). Frozen for Phase 1.
 *
 * <p>Canonical objects are held at {@link ApiVersion#LATEST}; a request at an older version is
 * rendered by applying the chain newest to oldest, one transformer per pair of adjacent versions.
 */
public interface ResponseTransformer {

    ApiVersion from();

    ApiVersion to();

    /** Transforms one canonical object of the given type down to {@link #to()}. */
    JsonNode down(String objectType, JsonNode canonical);
}
