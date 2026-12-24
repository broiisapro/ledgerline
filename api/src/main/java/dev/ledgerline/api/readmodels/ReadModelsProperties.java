package dev.ledgerline.api.readmodels;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Tables built from the event stream, for lists and reports.
 *
 * @param enabled whether the consumers run and the API reads these tables; the answers are the same
 *         either way
 */
@ConfigurationProperties(prefix = "ledgerline.readmodels")
public record ReadModelsProperties(boolean enabled) {
}
