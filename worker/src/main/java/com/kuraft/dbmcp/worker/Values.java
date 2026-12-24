package com.kuraft.dbmcp.worker;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Converts between database values and JSON values. */
final class Values {
    private static final BigDecimal SAFE_INTEGER = BigDecimal.valueOf(9_007_199_254_740_991L);

    private Values() {}

    /** For binary data, returns only the size. */
    static Map<String, Object> read(ResultSet rs, int maxRows, int maxBytes, int maxValueChars, boolean typedByValue) throws SQLException {
        return read(rs, maxRows, maxBytes, new Reader(maxValueChars, false), typedByValue);
    }

    static Map<String, Object> read(ResultSet rs, int maxRows, int maxBytes, Reader reader, boolean typedByValue) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int count = meta.getColumnCount();
        List<Map<String, Object>> columns = new ArrayList<>();
        int[] types = new int[count];
        for (int i = 1; i <= count; i++) {
            types[i - 1] = meta.getColumnType(i);
            Map<String, Object> column = new LinkedHashMap<>();
            column.put("name", meta.getColumnLabel(i));
            column.put("type", meta.getColumnTypeName(i));
            columns.add(column);
        }
        List<List<Object>> rows = new ArrayList<>();
        String truncatedBy = null;
        long bytes = 0;
        while (rs.next()) {
            if (rows.size() == maxRows) {
                truncatedBy = "rows";
                break;
            }
            List<Object> row = new ArrayList<>(count);
            long rowBytes = 2;
            for (int i = 1; i <= count; i++) {
                Object value = typedByValue ? reader.value(rs.getObject(i)) : reader.value(rs, i, types[i - 1]);
                rowBytes += size(value);
                row.add(value);
            }
            if (bytes + rowBytes > maxBytes) {
                truncatedBy = "bytes";
                break;
            }
            bytes += rowBytes;
            rows.add(row);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("columns", columns);
        r.put("rows", rows);
        r.put("truncatedBy", truncatedBy);
        return r;
    }

    /** Appends the rows that follow. If all is null, returns part as it is. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> merge(Map<String, Object> all, Map<String, Object> part) {
        if (all == null) return part;
        ((List<Object>) all.get("rows")).addAll((List<Object>) part.get("rows"));
        if (part.get("truncatedBy") != null) all.put("truncatedBy", part.get("truncatedBy"));
        return all;
    }

    /** How to read a value. With binaries, the content of binary data is also read, in the same form as a parameter (Base64). */
    record Reader(int maxChars, boolean binaries) {
        /** Decides by the type of the value itself. For products where the column's type is unreliable. */
        Object value(Object o) {
            return switch (o) {
                case null -> null;
                case Number n -> number(n.toString());
                case byte[] b -> binary(b);
                default -> {
                    String s = o.toString();
                    yield s.length() <= maxChars ? s : cutNote(s, maxChars, s.length());
                }
            };
        }

        Object value(ResultSet rs, int i, int type) throws SQLException {
            switch (type) {
                case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.DECIMAL, Types.NUMERIC,
                        Types.REAL, Types.FLOAT, Types.DOUBLE:
                    return number(rs.getString(i));
                case Types.BOOLEAN, Types.BIT: {
                    Object o = rs.getObject(i);
                    if (o == null || o instanceof Boolean) return o;
                    if (o instanceof byte[] b) return "b'" + new BigInteger(1, b).toString(2) + "'";
                    return rs.getString(i);
                }
                case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY: {
                    byte[] b = rs.getBytes(i);
                    return b == null ? null : binary(b);
                }
                case Types.BLOB: {
                    Blob b = rs.getBlob(i);
                    return b == null ? null : fits(b.length()) ? binary(b.getBytes(1, (int) b.length())) : onlySize(b.length());
                }
                case Types.CLOB, Types.NCLOB: {
                    Clob c = rs.getClob(i);
                    if (c == null) return null;
                    long length = c.length();
                    return length <= maxChars ? c.getSubString(1, (int) length) : cutNote(c.getSubString(1, maxChars), maxChars, length);
                }
                default: {
                    String s = rs.getString(i);
                    return s == null || s.length() <= maxChars ? s : cutNote(s, maxChars, s.length());
                }
            }
        }

        private boolean fits(long bytes) { return binaries && (bytes + 2) / 3 * 4 <= maxChars; }

        private Map<String, Object> binary(byte[] b) {
            if (!fits(b.length)) return onlySize(b.length);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "binary");
            m.put("value", Base64.getEncoder().encodeToString(b));
            return m;
        }

        private static Map<String, Object> onlySize(long bytes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "binary");
            m.put("bytes", bytes);
            return m;
        }
    }

    /** Makes a JSON number only if it can be written without rounding. Otherwise returns the string as it is. */
    static Object number(String text) {
        if (text == null) return null;
        try {
            BigDecimal n = new BigDecimal(text.strip());
            if (n.signum() == 0) return n.scale() > 15 ? text : n;
            boolean integer = n.scale() <= 0 || n.stripTrailingZeros().scale() <= 0;
            int exponent = n.precision() - n.scale();
            boolean exact = integer
                    ? n.abs().compareTo(SAFE_INTEGER) <= 0 && n.precision() <= 16
                    : n.precision() <= 15 && exponent > -15;
            return exact ? n : text;
        } catch (NumberFormatException e) {
            return text; // NaN, Infinity, currency and so on
        }
    }

    /** Whether the value was too long to be read in full. */
    static boolean isPartial(Object value) { return value instanceof Map<?, ?> m && !m.containsKey("value"); }

    /** The beginning of a string, together with the full length. */
    private static Map<String, Object> cutNote(String s, int max, long full) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "cut");
        m.put("text", cut(s, max));
        m.put("chars", full);
        return m;
    }

    /** Does not cut in the middle of an emoji or similar character. */
    static String cut(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max);
    }

    private static long size(Object value) {
        // An upper estimate of the size in bytes as JSON. A control character takes 6 bytes, as in \\u0000.
        if (value instanceof Map<?, ?> m && (m.containsKey("text") ? m.get("text") : m.get("value")) instanceof String text) return 48 + size(text);
        if (value instanceof String s) {
            long n = 3;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                n += c < 0x20 ? 6 : c == '"' || c == '\\' ? 2 : c < 0x80 ? 1 : 3;
            }
            return n;
        }
        return 48;
    }

    static void bind(PreparedStatement s, List<?> parameters, boolean typedByValue) throws SQLException, Failure {
        for (int i = 0; i < parameters.size(); i++) {
            try {
                bind(s, i + 1, typedByValue ? withoutDecimal(parameters.get(i)) : parameters.get(i));
            } catch (DateTimeException | IllegalArgumentException | ArithmeticException e) {
                throw new Failure("SQL_ERROR", "Parameter " + (i + 1) + " could not be read: " + e.getMessage());
            }
        }
    }

    /** Some drivers pass decimals and large integers as strings, which then cannot be compared with numbers. */
    private static Object withoutDecimal(Object p) {
        if (p instanceof BigDecimal || p instanceof BigInteger) return ((Number) p).doubleValue();
        if (p instanceof Map<?, ?> typed && "decimal".equals(typed.get("type")) && typed.get("value") != null)
            return new BigDecimal(typed.get("value").toString()).doubleValue();
        return p;
    }

    private static void bind(PreparedStatement s, int i, Object p) throws SQLException {
        switch (p) {
            case null -> s.setNull(i, Types.NULL);
            case String text -> s.setString(i, text);
            case Boolean b -> s.setBoolean(i, b);
            case Integer n -> s.setInt(i, n);
            case Long n -> s.setLong(i, n);
            case Double n -> s.setDouble(i, n);
            case BigInteger n -> s.setBigDecimal(i, new BigDecimal(n));
            case BigDecimal n -> s.setBigDecimal(i, n);
            case Map<?, ?> typed -> bindTyped(s, i, String.valueOf(typed.get("type")), typed.get("value"));
            default -> throw new IllegalArgumentException("This value cannot be used");
        }
    }

    private static void bindTyped(PreparedStatement s, int i, String type, Object raw) throws SQLException {
        if (raw == null) {
            s.setNull(i, Types.NULL);
            return;
        }
        String v = raw.toString();
        switch (type) {
            case "string" -> s.setString(i, v);
            case "integer" -> s.setLong(i, Long.parseLong(v));
            case "decimal" -> s.setBigDecimal(i, new BigDecimal(v));
            case "boolean" -> {
                if (!v.equals("true") && !v.equals("false")) throw new IllegalArgumentException("A boolean must be true or false");
                s.setBoolean(i, v.equals("true"));
            }
            case "date" -> s.setObject(i, LocalDate.parse(v));
            case "time" -> s.setObject(i, LocalTime.parse(v));
            case "timestamp" -> s.setObject(i, LocalDateTime.parse(v));
            case "timestamptz" -> s.setObject(i, OffsetDateTime.parse(v));
            case "uuid" -> s.setObject(i, UUID.fromString(v));
            case "binary" -> s.setBytes(i, Base64.getDecoder().decode(v));
            default -> throw new IllegalArgumentException("Unknown type: " + type
                    + " (available types: string, integer, decimal, boolean, date, time, timestamp, timestamptz, uuid, binary)");
        }
    }
}
