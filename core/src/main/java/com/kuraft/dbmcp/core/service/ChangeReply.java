package com.kuraft.dbmcp.core.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** ドライバ用プロセスが返した、変更の結果。値がないことは、その製品や文では分からないことを表す。 */
record ChangeReply(Map<String, Object> reply) {
    /** 確定しなかった理由。expected、approved、limit、unknown のどれかか、null。 */
    String stopped() { return (String) reply.get("stopped"); }

    /** DBが返した、変わった行数。 */
    private Long changedRows() { return number("changedRows"); }

    /** トリガーや外部キーの連動で変わった行数。 */
    Long otherRows() { return number("otherRows"); }

    /** TRUNCATEとDROPで消える行数。 */
    Long emptiedRows() { return number("emptiedRows"); }

    private List<?> emptiedTables() { return reply.get("emptiedTables") instanceof List<?> l ? l : List.of(); }

    private Long number(String key) { return reply.get(key) instanceof Number n ? n.longValue() : null; }

    /** 上限と比べる行数。 */
    long affected() {
        long all = 0;
        for (Long n : new Long[] {changedRows(), otherRows(), emptiedRows()}) if (n != null) all += n;
        return all;
    }

    List<String> warnings() { return reply.get("warnings") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of(); }

    /** 下見で見せる、変わる行の一部。 */
    Map<?, ?> sample() { return (Map<?, ?>) reply.get("sample"); }

    /** 「3 行（連動してほかに 4 行）」のように、人とAIに見せる件数。言うことがなければ空。 */
    String count() {
        if (changedRows() != null) return changedRows() + " 行" + (otherRows() != null && otherRows() > 0 ? "（連動してほかに " + otherRows() + " 行）" : "");
        if (reply.get("emptiedTables") == null) return reply.containsKey("emptiedRows") ? "消える行数は不明です" : "";
        if (emptiedTables().isEmpty()) return "";
        String tables = emptiedTables().size() == 1 ? "" : "（" + emptiedTables().size() + "つの表）";
        return emptiedRows() == null ? "消える行数は不明です" + tables : emptiedRows() + " 行" + tables + "が消えます";
    }

    void addCounts(Map<String, Object> m) {
        List<Object> warnings = new ArrayList<>();
        if (changedRows() != null) m.put("changedRowCount", changedRows());
        if (otherRows() != null && otherRows() > 0) {
            m.put("otherChangedRowCount", otherRows());
            warnings.add("トリガーや外部キーの連動などで、ほかに " + otherRows() + " 行が変わります");
        }
        if (emptiedRows() != null) m.put("removedRowCount", emptiedRows());
        if (!emptiedTables().isEmpty()) m.put("removedFrom", emptiedTables());
        warnings.addAll(warnings());
        if (!warnings.isEmpty()) m.put("warnings", warnings);
    }

    /** RETURNING の行と、自動で付いた番号。 */
    void addRows(Map<String, Object> m) {
        if (reply.get("returned") instanceof Map<?, ?> r) {
            m.put("columns", r.get("columns"));
            m.put("rows", r.get("rows"));
            if (r.get("truncatedBy") != null) m.put("rowsOmitted", "RETURNING の行は多いので、一部だけを返しました");
            m.put("notice", Results.NOTICE);
        }
        if (reply.get("generatedKeys") instanceof Map<?, ?> k && k.get("columns") instanceof List<?> columns && !columns.isEmpty())
            m.put("generatedKeys", Map.of("columns", columns.stream().map(c -> ((Map<?, ?>) c).get("name")).toList(), "rows", k.get("rows")));
        if (reply.get("generatedKeysProblem") != null) m.put("generatedKeysUnavailable", reply.get("generatedKeysProblem"));
        if (reply.get("savedRowsProblem") != null) m.put("valuesNotKept", reply.get("savedRowsProblem"));
    }

    void record(Map<String, Object> record) {
        for (String key : List.of("changedRows", "otherRows", "emptiedRows", "emptiedTables", "committed"))
            if (reply.get(key) != null) record.put(key, reply.get(key));
    }

    /** 変更前の行を、いくつファイルに残したか。 */
    void recordSavedRows(Map<String, Object> record) {
        for (String key : List.of("savedRows", "savedRowsProblem")) if (reply.get(key) != null) record.put(key, reply.get(key));
    }
}
