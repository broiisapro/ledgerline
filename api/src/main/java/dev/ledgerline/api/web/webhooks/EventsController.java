package dev.ledgerline.api.web.webhooks;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.webhooks.EventFeedService;
import dev.ledgerline.api.webhooks.EventFeedService.StoredEvent;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The merchant's event feed (FR-1.20, the contract's {@code /v1/events}): what the transactional
 * outbox committed, newest first, filtered by type or aggregate. The payload is the canonical event
 * object; the version-transform advice renders it at the request's API version (FR-1.21).
 */
@RestController
@RequestMapping("/v1/events")
public class EventsController {

    private final EventFeedService events;
    private final CurrentMerchant currentMerchant;

    public EventsController(EventFeedService events, CurrentMerchant currentMerchant) {
        this.events = events;
        this.currentMerchant = currentMerchant;
    }

    /** {@code GET /v1/events}; newest first, cursor-paged. */
    @GetMapping
    public EventList list(@RequestParam(required = false) String type,
            @RequestParam(name = "aggregate_id", required = false) String aggregateId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        Page<StoredEvent> page = events.list(currentMerchant.require(), type, aggregateId, cursor, limit,
                currentMerchant.apiVersion());
        return new EventList(page.items(), page.next().map(Cursor::value).orElse(null));
    }

    /** {@code GET /v1/events/{id}}. */
    @GetMapping("/{id}")
    public StoredEvent get(@PathVariable String id) {
        return events.get(currentMerchant.require(), id, currentMerchant.apiVersion());
    }

    /** The contract's {@code EventList}. */
    public record EventList(List<StoredEvent> data, String nextCursor) {
    }
}
