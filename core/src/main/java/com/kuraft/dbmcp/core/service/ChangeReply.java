package com.kuraft.dbmcp.core.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The result of a change as returned by the driver process. A missing value means that the product or the statement does not tell. */
record ChangeReply(Map<String, Object> reply) {
    /** Why the change was not committed: expected, approved, limit or unknown. Otherwise null. */
    String stopped() { return (String) reply.get("stopped"); }

    /** The number of changed rows that the database returned. */
    private Long changedRows() { return number("changedRows"); }

    /** The number of rows changed as a side effect, by triggers and foreign keys. */
    Long otherRows() { return number("otherRows"); }

    /** The number of rows that TRUNCATE or DROP deletes. */
    Long emptiedRows() { return number("emptiedRows"); }

    private List<?> emptiedTables() { return reply.get("emptiedTables") instanceof List<?> l ? l : List.of(); }

    private Long number(String key) { return reply.get(key) instanceof Number n ? n.longValue() : null; }

    /** The number of rows to compare with the limit. */
    long affected() {
        long all = 0;
        for (Long n : new Long[] {changedRows(), otherRows(), emptiedRows()}) if (n != null) all += n;
        return all;
    }

    List<String> warnings() { return reply.get("warnings") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of(); }

    /** Some of the affected rows, to show in a preview. */
    Map<?, ?> sample() { return (Map<?, ?>) reply.get("sample"); }

    /** The counts to show to people and the AI. Short, because they go on the first line of the confirmation form, for example "3 rows (plus 4 as a side effect)". Empty if there is nothing to say. */
    String count() {
        if (changedRows() != null) return Text.rows(changedRows()) + (otherRows() != null && otherRows() > 0 ? " (plus " + otherRows() + " as a side effect)" : "");
        if (reply.get("emptiedTables") == null) return reply.containsKey("emptiedRows") ? "Unknown row loss" : "";
        if (emptiedTables().isEmpty()) return "";
        String tables = emptiedTables().size() == 1 ? "" : " in " + emptiedTables().size() + " tables";
        return (emptiedRows() == null ? "Unknown row loss" : Text.rows(emptiedRows()) + " lost") + tables;
    }

    void addCounts(Map<String, Object> m) {
        List<Object> warnings = new ArrayList<>();
        if (changedRows() != null) m.put("changedRowCount", changedRows());
        if (otherRows() != null && otherRows() > 0) {
            m.put("otherChangedRowCount", otherRows());
            warnings.add("Rows that also change as a side effect, for example through triggers or foreign keys: " + otherRows());
        }
        if (emptiedRows() != null) m.put("removedRowCount", emptiedRows());
        if (!emptiedTables().isEmpty()) m.put("removedFrom", emptiedTables());
        warnings.addAll(warnings());
        if (!warnings.isEmpty()) m.put("warnings", warnings);
    }

    /** The rows of RETURNING and the generated keys. */
    void addRows(Map<String, Object> m) {
        if (reply.get("returned") instanceof Map<?, ?> r) {
            m.put("columns", r.get("columns"));
            m.put("rows", r.get("rows"));
            if (r.get("truncatedBy") != null) m.put("rowsOmitted", "RETURNING gave too many rows, so only some of them are included");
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

    /** How many of the earlier rows were kept in the file. */
    void recordSavedRows(Map<String, Object> record) {
        for (String key : List.of("savedRows", "savedRowsProblem")) if (reply.get(key) != null) record.put(key, reply.get(key));
    }
}
