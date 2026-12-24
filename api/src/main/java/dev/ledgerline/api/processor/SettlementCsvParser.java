package dev.ledgerline.api.processor;

import dev.ledgerline.core.CurrencyCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Parses the FR-1.23 settlement CSV into {@link ProcessorClient.SettlementFile}. Shared by both
 * adapters so the HTTP response and the in-process file are read by exactly the same code.
 *
 * <p>A small RFC 4180 reader (quoted fields, doubled quotes, CRLF or LF line endings); the header
 * and every row's business date are validated, so a corrupted or unexpected file fails loudly
 * instead of silently reconciling against the wrong records. The SHA-256 is over the raw bytes the
 * file was received as, which is what the reconciliation run records.
 */
public final class SettlementCsvParser {

    static final String HEADER = "settlement_date,record_type,processor_ref,idempotency_key,"
            + "ledgerline_object_id,merchant_ref,currency,gross_minor,processor_fee_minor,net_minor,occurred_at";
    private static final int COLUMNS = 11;

    private SettlementCsvParser() {
    }

    public static ProcessorClient.SettlementFile parse(LocalDate businessDateUtc, byte[] raw) {
        List<List<String>> rows = readRows(new String(raw, StandardCharsets.UTF_8));
        if (rows.isEmpty() || !isHeader(rows.getFirst())) {
            throw new ProcessorClientException("invalid_settlement_file",
                    "the settlement file does not start with the FR-1.23 header");
        }
        List<ProcessorClient.SettlementRecord> records = new ArrayList<>();
        for (List<String> row : rows.subList(1, rows.size())) {
            if (row.size() == 1 && row.getFirst().isEmpty()) {
                continue;
            }
            records.add(record(businessDateUtc, row));
        }
        return new ProcessorClient.SettlementFile(businessDateUtc, sha256(raw), List.copyOf(records));
    }

    private static ProcessorClient.SettlementRecord record(LocalDate businessDateUtc, List<String> row) {
        if (row.size() != COLUMNS) {
            throw new ProcessorClientException("invalid_settlement_file",
                    "expected " + COLUMNS + " columns, found " + row.size());
        }
        if (!businessDateUtc.toString().equals(row.get(0))) {
            throw new ProcessorClientException("invalid_settlement_file",
                    "row for " + row.get(0) + " appeared in the file for " + businessDateUtc);
        }
        try {
            return new ProcessorClient.SettlementRecord(
                    row.get(1),
                    row.get(2),
                    row.get(3),
                    row.get(4),
                    row.get(5),
                    CurrencyCode.valueOf(row.get(6)),
                    Long.parseLong(row.get(7)),
                    Long.parseLong(row.get(8)),
                    Long.parseLong(row.get(9)),
                    Instant.parse(row.get(10)));
        } catch (IllegalArgumentException failure) {
            throw new ProcessorClientException("invalid_settlement_file",
                    "row is not parseable: " + String.join(",", row), failure);
        }
    }

    private static boolean isHeader(List<String> row) {
        return row.size() == COLUMNS && String.join(",", row).equals(HEADER);
    }

    private static List<List<String>> readRows(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int index = 0;
        while (index < text.length()) {
            char character = text.charAt(index);
            if (inQuotes) {
                if (character == '"') {
                    if (index + 1 < text.length() && text.charAt(index + 1) == '"') {
                        field.append('"');
                        index += 2;
                        continue;
                    }
                    inQuotes = false;
                } else {
                    field.append(character);
                }
            } else if (character == '"') {
                inQuotes = true;
            } else if (character == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (character == '\r' || character == '\n') {
                if (character == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n') {
                    index++;
                }
                row.add(field.toString());
                field.setLength(0);
                rows.add(List.copyOf(row));
                row.clear();
            } else {
                field.append(character);
            }
            index++;
        }
        if (!row.isEmpty() || !field.isEmpty()) {
            row.add(field.toString());
            rows.add(List.copyOf(row));
        }
        return rows;
    }

    static String sha256(byte[] raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 must be available", impossible);
        }
    }
}
