package dev.ledgerline.api.rails;

import dev.ledgerline.api.processor.ProcessorProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Which rail adapter to use: {@code ledgerline.rail.mode=embedded|http}
 * ({@code LEDGERLINE_RAIL_MODE}). Left unset it follows {@code ledgerline.processor.mode}. The
 * simulator's address and timeouts are always the processor's, because one service serves both.
 */
@ConfigurationProperties("ledgerline.rail")
public record RailProperties(ProcessorProperties.Mode mode) {

    ProcessorProperties.Mode modeOr(ProcessorProperties.Mode processorMode) {
        return mode == null ? processorMode : mode;
    }
}
