package dev.ledgerline.api.recon;

import java.util.List;

/**
 * The breaks CSV export of FR-1.24: RFC 4180 (comma-separated, CRLF line endings, quotes doubled
 * and fields quoted only when they need it) with the documented header
 * {@code break_type,settlement_date,record_type,processor_ref,idempotency_key,ledgerline_object_id,currency,gross_minor,processor_fee_minor,net_minor,occurred_at}.
 *
 * <p>A break whose ledger side is missing ({@code MISSING_IN_LEDGER}) has no file row, so its
 * amounts fall back to the ledger side and its {@code processor_fee_minor}, {@code net_minor} and
 * {@code occurred_at} come out empty; the header always stays the same.
 */
public final class ReconCsv {

    static final String HEADER = "break_type,settlement_date,record_type,processor_ref,idempotency_key,"
            + "ledgerline_object_id,currency,gross_minor,processor_fee_minor,net_minor,occurred_at";
    private static final String LINE_END = "\r\n";

    private ReconCsv() {
    }

    public static String write(List<ReconBreakCsvRow> rows) {
        StringBuilder csv = new StringBuilder(HEADER).append(LINE_END);
        for (ReconBreakCsvRow row : rows) {
            csv.append(field(row.breakType())).append(',')
                    .append(field(row.settlementDate() == null ? null : row.settlementDate().toString())).append(',')
                    .append(field(row.recordType())).append(',')
                    .append(field(row.processorRef())).append(',')
                    .append(field(row.idempotencyKey())).append(',')
                    .append(field(row.ledgerlineObjectId())).append(',')
                    .append(field(row.currency())).append(',')
                    .append(field(row.grossMinor() == null ? null : row.grossMinor().toString())).append(',')
                    .append(field(row.processorFeeMinor() == null ? null : row.processorFeeMinor().toString())).append(',')
                    .append(field(row.netMinor() == null ? null : row.netMinor().toString())).append(',')
                    .append(field(row.occurredAt()))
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
