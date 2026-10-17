package dev.ledgerline.api.idempotency;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A completed response that can be replayed byte for byte: status, the allowlisted headers and the
 * exact body (FR-1.18). The body is a byte array, so equality and the accessor are implemented
 * explicitly rather than left to array identity.
 */
public record StoredResponse(int status, Map<String, List<String>> headers, byte[] body) {

    public StoredResponse {
        headers = Map.copyOf(Objects.requireNonNull(headers, "headers"));
        body = Objects.requireNonNull(body, "body").clone();
    }

    @Override
    public byte[] body() {
        return body.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof StoredResponse that
                && status == that.status
                && headers.equals(that.headers)
                && Arrays.equals(body, that.body);
    }

    @Override
    public int hashCode() {
        return 31 * 31 * status + 31 * headers.hashCode() + Arrays.hashCode(body);
    }
}
