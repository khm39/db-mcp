package com.kuraft.dbmcp.mcp;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** ツールの入力を読む。間違いは、直し方が分かる文で断る。 */
final class Args {
    private final Map<String, Object> values;

    Args(Map<String, Object> values, Set<String> known) throws DbmcpException {
        this.values = values == null ? Map.of() : values;
        TreeSet<String> unknown = new TreeSet<>(this.values.keySet());
        unknown.removeAll(known);
        if (!unknown.isEmpty())
            throw invalid("知らない入力です: " + String.join("、", unknown) + "。使える入力: " + (known.isEmpty() ? "なし" : String.join("、", new TreeSet<>(known))));
    }

    String text(String name) throws DbmcpException {
        Object v = values.get(name);
        if (v == null) return null;
        if (!(v instanceof String s)) throw invalid(name + " には文字列を渡してください");
        return s.isBlank() ? null : s;
    }

    String required(String name) throws DbmcpException {
        String s = text(name);
        if (s == null) throw invalid(name + " が要ります");
        return s;
    }

    Integer integer(String name) throws DbmcpException {
        Object v = values.get(name);
        if (v == null) return null;
        if (v instanceof Number n && n.doubleValue() == n.intValue()) return n.intValue();
        if (v instanceof String s && s.matches("\\d{1,9}")) return Integer.valueOf(s);
        throw invalid(name + " には整数を渡してください");
    }

    int offset() throws DbmcpException {
        Integer n = integer("offset");
        if (n != null && n < 0) throw invalid("offset は 0 以上です");
        return n == null ? 0 : n;
    }

    @SuppressWarnings("unchecked")
    List<Object> list(String name) throws DbmcpException {
        Object v = values.get(name);
        if (v == null) return List.of();
        if (v instanceof List<?> l) return (List<Object>) l;
        throw invalid(name + " には値の並びを渡してください");
    }

    Integer count(String name) throws DbmcpException {
        Integer n = integer(name);
        if (n != null && n < 0) throw invalid(name + " は 0 以上です");
        return n;
    }

    /** queryParameters か queryParameterSets。どちらもなければ、パラメータのない1組。 */
    List<List<Object>> sets() throws DbmcpException {
        List<Object> sets = list("queryParameterSets"), one = list("queryParameters");
        if (values.get("queryParameterSets") == null) return List.of(one);
        if (!one.isEmpty()) throw invalid("queryParameters と queryParameterSets は、どちらか1つだけを渡してください");
        if (sets.isEmpty()) throw invalid("queryParameterSets が空です");
        List<List<Object>> r = new java.util.ArrayList<>();
        for (Object s : sets) {
            if (!(s instanceof List<?> l)) throw invalid("queryParameterSets には、値の並びをさらに並べてください。例: [[1, \"a\"], [2, \"b\"]]");
            r.add(new java.util.ArrayList<>(l));
        }
        return r;
    }

    static DbmcpException invalid(String message) { return new DbmcpException(ErrorCode.INVALID_ARGUMENT, message); }
}
