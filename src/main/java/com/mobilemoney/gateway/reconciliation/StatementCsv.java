package com.mobilemoney.gateway.reconciliation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Reads a provider's statement export (CSV, first row the header) into statement lines, in the layout of
 * {@link StatementFormats.Format}. Quoted fields may hold the delimiter and doubled quotes. Amounts may have
 * thousands separators and decimals (rounded to whole shillings). A row that cannot be read fails the whole file,
 * with its row number: a statement is imported whole or not at all.
 */
final class StatementCsv {

    private StatementCsv() {}

    static List<ProviderStatements.NewLine> read(String csv, StatementFormats.Format format) {
        if (csv == null || csv.isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "The file is empty");
        }
        char delimiter = format.delimiter() == null || format.delimiter().isEmpty() ? ',' : format.delimiter().charAt(0);
        List<List<String>> rows = parse(csv.startsWith("﻿") ? csv.substring(1) : csv, delimiter);
        if (rows.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "The file has no header");
        }
        Map<String, Integer> header = new HashMap<>();
        List<String> names = rows.get(0);
        for (int i = 0; i < names.size(); i++) {
            header.put(names.get(i).trim().toLowerCase(Locale.ROOT), i);
        }
        Integer tx = index(header, format, "transaction_id", true);
        Integer ext = index(header, format, "external_id", false);
        Integer kind = index(header, format, "kind", false);
        Integer amount = index(header, format, "amount", true);
        Integer fee = index(header, format, "fee", false);
        Integer at = index(header, format, "occurred_at", true);
        Integer desc = index(header, format, "description", false);
        DateTimeFormatter pattern = format.dateFormat() == null || format.dateFormat().isBlank() ? null
                : DateTimeFormatter.ofPattern(format.dateFormat(), Locale.ENGLISH);

        List<ProviderStatements.NewLine> lines = new ArrayList<>();
        for (int r = 1; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            if (row.stream().allMatch(String::isBlank)) {
                continue;
            }
            int number = r + 1;
            try {
                BigDecimal raw = money(cell(row, amount));
                ProviderStatements.Kind k = kind == null ? (raw.signum() < 0 ? ProviderStatements.Kind.DEBIT
                        : ProviderStatements.Kind.CREDIT) : kind(cell(row, kind), format);
                long fees = fee == null || cell(row, fee).isBlank() ? 0 : whole(money(cell(row, fee)).abs());
                lines.add(new ProviderStatements.NewLine(cell(row, tx), ext == null ? null : cell(row, ext), k,
                        whole(raw.abs()), fees, time(cell(row, at), pattern, format), desc == null ? null : cell(row, desc)));
            } catch (ApiException e) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "Row " + number + ": " + e.getMessage());
            } catch (RuntimeException e) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "Row " + number + " cannot be read: " + e.getMessage());
            }
        }
        return lines;
    }

    private static Integer index(Map<String, Integer> header, StatementFormats.Format format, String canonical,
                                 boolean required) {
        String name = format.column(canonical).trim().toLowerCase(Locale.ROOT);
        Integer i = header.get(name);
        if (i == null && required) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "The file has no '" + format.column(canonical)
                    + "' column (for " + canonical + ")");
        }
        return i;
    }

    private static String cell(List<String> row, int i) {
        return i < row.size() ? row.get(i).trim() : "";
    }

    private static ProviderStatements.Kind kind(String value, StatementFormats.Format format) {
        if (format.kinds() != null) {
            for (Map.Entry<String, String> e : format.kinds().entrySet()) {
                if (e.getValue().equalsIgnoreCase(value)) {
                    return ProviderStatements.Kind.valueOf(e.getKey().toUpperCase(Locale.ROOT).replace('-', '_'));
                }
            }
        }
        try {
            return ProviderStatements.Kind.valueOf(value.toUpperCase(Locale.ROOT).replace(' ', '_'));
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Unknown kind '" + value + "'");
        }
    }

    private static BigDecimal money(String s) {
        String v = s.replace(",", "").replace(" ", "").replace("UGX", "");
        if (v.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "No amount");
        }
        return new BigDecimal(v);
    }

    private static long whole(BigDecimal v) {
        return v.setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static Instant time(String s, DateTimeFormatter pattern, StatementFormats.Format format) {
        if (s.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "No time");
        }
        try {
            if (pattern != null) {
                try {
                    return LocalDateTime.parse(s, pattern).atZone(format.zone()).toInstant();
                } catch (DateTimeParseException e) {
                    return LocalDate.parse(s, pattern).atStartOfDay(format.zone()).toInstant();
                }
            }
            if (s.length() == 10) {
                return LocalDate.parse(s).atStartOfDay(format.zone()).toInstant();
            }
            try {
                return OffsetDateTime.parse(s).toInstant();
            } catch (DateTimeParseException e) {
                return LocalDateTime.parse(s.replace(' ', 'T')).atZone(format.zone()).toInstant();
            }
        } catch (DateTimeParseException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Unreadable time '" + s + "'");
        }
    }

    /** RFC 4180-ish: quoted fields, doubled quotes, CRLF or LF. */
    static List<List<String>> parse(String text, char delimiter) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == delimiter) {
                row.add(field.toString());
                field.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(field.toString());
                field.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                field.append(c);
            }
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }
}
