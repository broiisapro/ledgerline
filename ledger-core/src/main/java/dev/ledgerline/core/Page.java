package dev.ledgerline.core;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** One page of results plus the cursor of the next page, when there is one. */
public record Page<T>(List<T> items, Optional<Cursor> next) {

    public Page {
        items = List.copyOf(Objects.requireNonNull(items, "items"));
        next = Objects.requireNonNull(next, "next");
    }

    public static <T> Page<T> of(List<T> items, Cursor next) {
        return new Page<>(items, Optional.ofNullable(next));
    }

    public static <T> Page<T> last(List<T> items) {
        return new Page<>(items, Optional.empty());
    }

    public boolean hasMore() {
        return next.isPresent();
    }
}
