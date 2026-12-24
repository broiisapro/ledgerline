package dev.ledgerline.api.recon;

import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.core.CurrencyCode;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jooq.JSONB;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JSON shapes the reconciliation tables store: the two sides of a break
 * ({@code settlement_side} / {@code ledger_side}) and the run's {@code breaks_by_type} summary.
 * Keeping them in one place is what lets the repository, the HTTP response and the CSV export read
 * exactly the same facts.
 */
final class ReconJson {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ReconJson() {
    }

    /** The settlement side of a break: the file record, always at the contract's field names. */
    static String settlementSide(ProcessorClient.SettlementRecord record) {
        Map<String, Object> side = new LinkedHashMap<>();
        side.put("record_type", record.recordType());
        side.put("processor_ref", record.processorRef());
        putIfPresent(side, "idempotency_key", record.idempotencyKey());
        putIfPresent(side, "ledgerline_object_id", record.ledgerlineObjectId());
        putIfPresent(side, "merchant_ref", record.merchantRef());
        side.put("currency", record.currency().name());
        side.put("gross_minor", record.grossMinor());
        side.put("processor_fee_minor", record.processorFeeMinor());
        side.put("net_minor", record.netMinor());
        side.put("occurred_at", record.occurredAt().toString());
        return JSON.writeValueAsString(side);
    }

    /** The ledger side of a break: which object the record should have matched. */
    static String ledgerSide(LedgerItem item) {
        Map<String, Object> side = new LinkedHashMap<>();
        side.put("object_type", item.objectType());
        side.put("record_type", recordTypeOf(item.objectType()));
        side.put("object_id", item.objectId());
        putIfPresent(side, "processor_ref", item.processorRef());
        side.put("currency", item.currency().name());
        side.put("gross_minor", item.grossMinor());
        putIfPresent(side, "entry_id", item.entryId());
        return JSON.writeValueAsString(side);
    }

    /** The run report as the canonical object of the {@code reconciliation.completed} event. */
    static Map<String, Object> runObject(ReconRun run) {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("id", run.id());
        object.put("settlement_date", run.settlementDate().toString());
        // absent means card, as in the API's responses
        if (run.type() != ReconRunType.CARD) {
            object.put("run_type", run.type().wireName());
        }
        object.put("status", run.status());
        object.put("started_at", run.startedAt().toString());
        if (run.completedAt() != null) {
            object.put("completed_at", run.completedAt().toString());
        }
        object.put("matched_count", run.matchedCount());
        object.put("breaks_count", run.breaksCount());
        Map<String, Object> byType = new LinkedHashMap<>();
        for (ReconBreakType type : ReconBreakType.values()) {
            byType.put(type.jsonName(), run.breaksByType().getOrDefault(type, 0));
        }
        object.put("breaks_by_type", byType);
        return object;
    }

    /** The {@code breaks_by_type} summary of a completed run. */
    static String summary(Map<ReconBreakType, Integer> breaksByType) {
        Map<String, Object> summary = new LinkedHashMap<>();
        for (ReconBreakType type : ReconBreakType.values()) {
            summary.put(type.jsonName(), breaksByType.getOrDefault(type, 0));
        }
        return JSON.writeValueAsString(summary);
    }

    static Map<ReconBreakType, Integer> breaksByType(JSONB summary) {
        Map<ReconBreakType, Integer> counts = emptyCounts();
        if (summary == null || summary.data() == null || summary.data().isBlank()) {
            return counts;
        }
        JsonNode node = JSON.readTree(summary.data());
        node.properties().forEach(entry -> ReconBreakType.fromJsonName(entry.getKey())
                .ifPresent(type -> counts.put(type, entry.getValue().asInt())));
        return counts;
    }

    static Map<ReconBreakType, Integer> emptyCounts() {
        Map<ReconBreakType, Integer> counts = new LinkedHashMap<>();
        for (ReconBreakType type : ReconBreakType.values()) {
            counts.put(type, 0);
        }
        return counts;
    }

    /** The contract's record type for one ledger object type. */
    static String recordTypeOf(String objectType) {
        return switch (objectType) {
            case "payment_intent" -> "CHARGE";
            case "refund" -> "REFUND";
            case "payout" -> "PAYOUT";
            case "dispute" -> "DISPUTE";
            case "dispute_reversal" -> "DISPUTE_REVERSAL";
            case "money_request" -> "MONEY_REQUEST";
            default -> objectType.toUpperCase(java.util.Locale.ROOT);
        };
    }

    /** The facts both sides of a stored break carry, flattened for the view and the CSV export. */
    record Sides(String recordType, String idempotencyKey, String ledgerlineObjectId, CurrencyCode currency,
                 Long settlementGrossMinor, Long ledgerGrossMinor, Long processorFeeMinor, Long netMinor,
                 String occurredAt, String entryId) {

        static Sides read(JSONB settlementSide, JSONB ledgerSide) {
            JsonNode settlement = node(settlementSide);
            JsonNode ledger = node(ledgerSide);
            String recordType = settlement == null ? text(ledger, "record_type") : text(settlement, "record_type");
            String idempotencyKey = settlement == null ? null : text(settlement, "idempotency_key");
            String ledgerlineObjectId = settlement == null ? text(ledger, "object_id")
                    : text(settlement, "ledgerline_object_id");
            if (ledgerlineObjectId == null && ledger != null) {
                ledgerlineObjectId = text(ledger, "object_id");
            }
            String currencyName = settlement == null ? text(ledger, "currency") : text(settlement, "currency");
            return new Sides(recordType, idempotencyKey, ledgerlineObjectId,
                    currencyName == null ? null : CurrencyCode.valueOf(currencyName),
                    longValue(settlement, "gross_minor"), longValue(ledger, "gross_minor"),
                    longValue(settlement, "processor_fee_minor"), longValue(settlement, "net_minor"),
                    text(settlement, "occurred_at"), ledger == null ? null : text(ledger, "entry_id"));
        }
    }

    static Sides readSides(JSONB settlementSide, JSONB ledgerSide) {
        return Sides.read(settlementSide, ledgerSide);
    }

    private static JsonNode node(JSONB json) {
        return json == null || json.data() == null || json.data().isBlank() ? null : JSON.readTree(json.data());
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.get(field) == null || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asString();
    }

    private static Long longValue(JsonNode node, String field) {
        if (node == null || node.get(field) == null || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asLong();
    }

    private static void putIfPresent(Map<String, Object> map, String key, String value) {
        if (value != null && !value.isEmpty()) {
            map.put(key, value);
        }
    }
}
