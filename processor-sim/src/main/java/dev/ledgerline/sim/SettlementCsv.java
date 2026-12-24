package dev.ledgerline.sim;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * The FR-1.23 settlement CSV writer: UTF-8 text, the exact header
 * {@code settlement_date,record_type,processor_ref,idempotency_key,ledgerline_object_id,merchant_ref,currency,gross_minor,processor_fee_minor,net_minor,occurred_at},
 * RFC 4180 quoting and CRLF line endings, {@code occurred_at} in RFC 3339 UTC.
 *
 * <p>This is the only place that formats settlement bytes; the engine hands it rows that already
 * carry the business date's records.
 */
public final class SettlementCsv {

    static final String HEADER = "settlement_date,record_type,processor_ref,idempotency_key,"
            + "ledgerline_object_id,merchant_ref,currency,gross_minor,processor_fee_minor,net_minor,occurred_at";
    private static final String LINE_END = "\r\n";

    private SettlementCsv() {
    }

    public static String write(LocalDate businessDateUtc, List<SettlementRow> rows) {
        StringBuilder csv = new StringBuilder(HEADER).append(LINE_END);
        for (SettlementRow row : rows) {
            csv.append(field(businessDateUtc.format(DateTimeFormatter.ISO_LOCAL_DATE))).append(',')
                    .append(field(row.recordType())).append(',')
                    .append(field(row.processorRef())).append(',')
                    .append(field(row.idempotencyKey())).append(',')
                    .append(field(row.ledgerlineObjectId())).append(',')
                    .append(field(row.merchantRef())).append(',')
                    .append(field(row.currency().name())).append(',')
                    .append(row.grossMinor()).append(',')
                    .append(row.processorFeeMinor()).append(',')
                    .append(row.netMinor()).append(',')
                    .append(field(DateTimeFormatter.ISO_INSTANT.format(row.occurredAt())))
                    .append(LINE_END);
        }
        return csv.toString();
    }

    /** RFC 4180: quote when the field contains a comma, a quote, CR or LF; double embedded quotes. */
    static String field(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        boolean needsQuotes = false;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character == ',' || character == '"' || character == '\r' || character == '\n') {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }
}
