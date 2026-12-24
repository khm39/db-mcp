package com.kuraft.dbmcp.mcp;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Reads the input of a tool. For mistakes, refuses with a message that shows how to correct them. */
final class Args {
    static final int MAX_NAMES = 20;
    private final Map<String, Object> values;

    Args(Map<String, Object> values, Set<String> known) throws DbmcpException {
        this.values = values == null ? Map.of() : values;
        TreeSet<String> unknown = new TreeSet<>(this.values.keySet());
        unknown.removeAll(known);
        if (!unknown.isEmpty())
            throw invalid("Unknown input: " + String.join(", ", unknown) + ". Available input: " + (known.isEmpty() ? "none" : String.join(", ", new TreeSet<>(known))));
    }

    String text(String name) throws DbmcpException {
        Object v = values.get(name);
        if (v == null) return null;
        if (!(v instanceof String s)) throw invalid(name + " must be a string");
        return s.isBlank() ? null : s;
    }

    String required(String name) throws DbmcpException {
        String s = text(name);
        if (s == null) throw invalid(name + " is required");
        return s;
    }

    Integer integer(String name) throws DbmcpException {
        Object v = values.get(name);
        if (v == null) return null;
        if (v instanceof Number n && n.doubleValue() == n.intValue()) return n.intValue();
        if (v instanceof String s && s.matches("\\d{1,9}")) return Integer.valueOf(s);
        throw invalid(name + " must be an integer");
    }

    int offset() throws DbmcpException {
        Integer n = integer("offset");
        if (n != null && n < 0) throw invalid("offset must be 0 or more");
        return n == null ? 0 : n;
    }

    @SuppressWarnings("unchecked")
    List<Object> list(String name) throws DbmcpException {
        Object v = values.get(name);
        if (v == null) return List.of();
        if (v instanceof List<?> l) return (List<Object>) l;
        throw invalid(name + " must be a list of values");
    }

    boolean has(String name) { return values.get(name) != null; }

    /** The names in one of two arguments: one for a single name, the other for several. */
    List<String> names(String one, String several) throws DbmcpException {
        String single = text(one);
        List<Object> list = list(several);
        if ((single == null) == list.isEmpty()) throw invalid("Pass either " + one + " or " + several);
        if (single != null) return List.of(single);
        if (list.size() > MAX_NAMES) throw invalid("Pass at most " + MAX_NAMES + " " + several);
        List<String> r = new java.util.ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof String s) || s.isBlank()) throw invalid(several + " must be a list of strings");
            if (!r.contains(s)) r.add(s);
        }
        return r;
    }

    Integer count(String name) throws DbmcpException {
        Integer n = integer(name);
        if (n != null && n < 0) throw invalid(name + " must be 0 or more");
        return n;
    }

    /** Either queryParameters or queryParameterSets. If neither is given, one set without parameters. */
    List<List<Object>> sets() throws DbmcpException {
        List<Object> sets = list("queryParameterSets"), one = list("queryParameters");
        if (values.get("queryParameterSets") == null) return List.of(one);
        if (!one.isEmpty()) throw invalid("Give either queryParameters or queryParameterSets, not both");
        if (sets.isEmpty()) throw invalid("queryParameterSets is empty");
        List<List<Object>> r = new java.util.ArrayList<>();
        for (Object s : sets) {
            if (!(s instanceof List<?> l)) throw invalid("queryParameterSets must be a list of lists of values, for example [[1, \"a\"], [2, \"b\"]]");
            r.add(new java.util.ArrayList<>(l));
        }
        return r;
    }

    static DbmcpException invalid(String message) { return new DbmcpException(ErrorCode.INVALID_ARGUMENT, message); }
}
