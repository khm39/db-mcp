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

/** DBの値とJSONの値の変換。 */
final class Values {
    private static final BigDecimal SAFE_INTEGER = BigDecimal.valueOf(9_007_199_254_740_991L);

    private Values() {}

    /** バイナリは、大きさだけを返す。 */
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

    /** 続きの行を足す。all がなければ part をそのまま返す。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> merge(Map<String, Object> all, Map<String, Object> part) {
        if (all == null) return part;
        ((List<Object>) all.get("rows")).addAll((List<Object>) part.get("rows"));
        if (part.get("truncatedBy") != null) all.put("truncatedBy", part.get("truncatedBy"));
        return all;
    }

    /** 1つの値の読み方。binaries なら、バイナリの中身も、パラメータと同じ形（Base64）で読む。 */
    record Reader(int maxChars, boolean binaries) {
        /** 値そのものの型で決める。列の型は当てにならない製品で使う。 */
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

    /** 丸めずに書ける数だけをJSONの数にし、ほかは文字列のまま返す。 */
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
            return text; // NaN、Infinity、通貨など
        }
    }

    /** 長すぎて、全体を読まなかった値か。 */
    static boolean isPartial(Object value) { return value instanceof Map<?, ?> m && !m.containsKey("value"); }

    /** 途中までの文字列。全体の長さも添える。 */
    private static Map<String, Object> cutNote(String s, int max, long full) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "cut");
        m.put("text", cut(s, max));
        m.put("chars", full);
        return m;
    }

    /** 絵文字などの途中で切らない。 */
    static String cut(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max);
    }

    private static long size(Object value) {
        // JSONでのバイト数の上限の見積もり。制御文字は \\u0000 の形で6バイトになる。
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
                throw new Failure("SQL_ERROR", "パラメータの" + (i + 1) + "番目を読めません: " + e.getMessage());
            }
        }
    }

    /** 小数や大きな整数を文字列として渡すドライバがあり、数と比べられなくなる。 */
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
            default -> throw new IllegalArgumentException("使えない値です");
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
                if (!v.equals("true") && !v.equals("false")) throw new IllegalArgumentException("boolean は true か false です");
                s.setBoolean(i, v.equals("true"));
            }
            case "date" -> s.setObject(i, LocalDate.parse(v));
            case "time" -> s.setObject(i, LocalTime.parse(v));
            case "timestamp" -> s.setObject(i, LocalDateTime.parse(v));
            case "timestamptz" -> s.setObject(i, OffsetDateTime.parse(v));
            case "uuid" -> s.setObject(i, UUID.fromString(v));
            case "binary" -> s.setBytes(i, Base64.getDecoder().decode(v));
            default -> throw new IllegalArgumentException("知らない型です: " + type
                    + "（使える型は string, integer, decimal, boolean, date, time, timestamp, timestamptz, uuid, binary）");
        }
    }
}
