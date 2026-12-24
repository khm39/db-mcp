package com.kuraft.dbmcp.worker;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs a single change, checks the row counts and then commits it. Rolls back if they do not match the expected count or exceed the limit.
 * For a change that cannot be rolled back (reversible is false), checks only the counts that can be taken beforehand, then runs it.
 */
final class Change {
    /** How much of a change can be rolled back. Null means that the product alone does not tell. */
    record Reversible(Boolean data, Boolean truncate, Boolean schema) {
        Map<String, Object> toMessage() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("data", data);
            m.put("truncate", truncate);
            m.put("schema", schema);
            return m;
        }

        Boolean of(String kind) {
            return switch (kind) {
                case "data" -> data;
                case "truncate" -> truncate;
                default -> schema;
            };
        }
    }

    private final Session session;
    private final Profile profile;
    private final Connection c;
    private final Map<String, Object> request;
    private final boolean reversible;
    private final boolean commit;
    /** One of data, truncate and schema. The database returns a row count only for data. */
    private final String kind;
    /** The sets of parameters when the same SQL is repeated. If there are none, a single empty set. */
    private final List<?> sets;

    private long changed;
    private Long others;
    private Emptied emptied;
    private final List<String> warnings = new ArrayList<>();
    private Map<String, Object> returned;
    private Map<String, Object> keys;
    private String keysProblem;
    /** What was learned by reading the affected rows first. Goes into the reply as it is. */
    private final Map<String, Object> matched = new LinkedHashMap<>();

    Change(Session session, Profile profile, Connection c, Map<String, Object> request) {
        this.session = session;
        this.profile = profile;
        this.c = c;
        this.request = request;
        this.reversible = flag("reversible");
        this.commit = flag("commit");
        this.kind = (String) request.get("kind");
        this.sets = request.get("parameterSets") instanceof List<?> l && !l.isEmpty() ? l : List.of(List.of());
    }

    private boolean flag(String key) { return Boolean.TRUE.equals(request.get(key)); }

    private Long limit(String key) { return request.get(key) instanceof Number n ? n.longValue() : null; }

    Map<String, Object> run() throws SQLException, Failure {
        begin();
        return reversible ? runReversible() : runIrreversible();
    }

    private Map<String, Object> runReversible() throws SQLException, Failure {
        Set<String> trial = null;
        if (flag("empties")) {
            // The database is asked what would be emptied: run once, mark the emptied tables, roll back, then count.
            execute(false);
            trial = profile.emptiedMark(c, kind);
            restart();
            List<Emptied.Table> tables = profile.emptiedTables(c, trial);
            emptied = Emptied.count(session, c, tables);
        }
        readMatched();
        long before = touched();
        try {
            execute(flag("generatedKeys"));
        } catch (SQLException e) {
            // Some products need permission to read the table as well to return generated keys. Give up on the keys and start again.
            if (!flag("generatedKeys") || !"42501".equals(e.getSQLState())) throw e;
            restart();
            before = touched();
            keysProblem = "The generated keys could not be retrieved because the write account cannot read this table";
            execute(false);
        }
        if (trial != null && !trial.equals(profile.emptiedMark(c, kind)))
            throw new Failure("SQL_ERROR", "The tables to be emptied changed while their rows were being counted, so the change was rolled back. Run it again");
        profile.checkConstraints(c);
        long after = touched();
        others = before < 0 || after < 0 ? null : Math.max(0, after - before - changed);

        String stopped = reasonToStop();
        boolean committed = commit && stopped == null;
        if (committed) commit();
        else {
            c.rollback();
            String left = profile.rollbackProblem(c);
            if (left != null) warnings.add(left);
        }
        return reply(committed, stopped);
    }

    private Map<String, Object> runIrreversible() throws SQLException, Failure {
        if (flag("empties")) emptied = Emptied.countNamed(session, c, (List<?>) request.get("emptiedNames"));
        String stopped = reasonToStop();
        if (!commit || stopped != null) return reply(false, stopped);
        readMatched();
        execute(flag("generatedKeys"));
        return reply(true, null);
    }

    /** Why the change must not be committed, or null. For a change that cannot be rolled back, checks only what is known before running it. */
    private String reasonToStop() {
        Long expected = limit("expectedRows"), max = limit("maxChangedRows");
        Long approvedOthers = limit("approvedOtherRows"), approvedEmptied = limit("approvedEmptiedRows");
        if (reversible && kind.equals("data") && expected != null && expected != changed) return "expected";
        if (emptied != null && emptied.rows() == null) {
            if (approvedEmptied != null) return "approved"; // A person saw a row count, but the rows can no longer be counted
            return commit && !flag("unknownIsApproved") ? "unknown" : null;
        }
        // Some databases return a count for CREATE TABLE AS as well, but no existing rows change.
        long all = (kind.equals("data") ? changed : 0) + (others == null ? 0 : others) + (emptied == null ? 0 : emptied.rows());
        if (max != null && all > max) return "limit";
        if (approvedOthers != null && others != null && !approvedOthers.equals(others)) return "approved";
        if (approvedEmptied != null && emptied != null && !approvedEmptied.equals(emptied.rows())) return "approved";
        return null;
    }

    private Map<String, Object> reply(boolean committed, String stopped) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("committed", committed);
        r.put("stopped", stopped);
        if (kind.equals("data")) r.put("changedRows", changed);
        r.put("otherRows", others);
        if (emptied != null) {
            r.put("emptiedRows", emptied.rows());
            r.put("emptiedTables", emptied.tables() == null ? null : emptied.tables().stream().limit(20).toList());
        }
        r.put("warnings", warnings.stream().distinct().limit(10).map(w -> Values.cut(session.hideSecrets(w), 500)).toList());
        r.put("returned", returned);
        r.put("generatedKeys", keys);
        r.put("generatedKeysProblem", keysProblem);
        r.putAll(matched);
        return r;
    }

    // ---- Before and after running ----

    private void begin() throws SQLException, Failure {
        c.setAutoCommit(!reversible);
        profile.beginWrite(c);
        // If a table's definition changed after the permission was decided, this would run a change that only seems to be reversible.
        if (reversible && Boolean.FALSE.equals(profile.reversible(c).of(kind)))
            throw new Failure("PREVIEW_UNAVAILABLE", "DB MCP cannot confirm that this change can be rolled back");
    }

    private void restart() throws SQLException, Failure {
        c.rollback();
        begin();
    }

    private long touched() throws SQLException { return kind.equals("data") ? profile.touchedRows(c) : -1; }

    private void readMatched() throws SQLException, Failure {
        if (!(request.get("matched") instanceof Map<?, ?> m)) return;
        MatchedRows rows = new MatchedRows(session, profile, c, m);
        if (request.get("sampleRows") instanceof Integer n && n > 0)
            matched.put("sample", rows.sample(sets, n, (Integer) request.get("maxBytes"), (Integer) request.get("maxValueChars")));
        // Anything over the limit will not be committed anyway, so it is not read.
        if (request.get("valuesFile") instanceof String file) matched.putAll(rows.save(sets, (Integer) request.get("maxChangedRows"), Path.of(file)));
    }

    private void commit() throws SQLException, Failure {
        session.beforeCommit();
        try {
            c.commit();
        } catch (SQLException e) {
            // If the connection is still alive, the database refused the commit. If it is gone, there is no telling whether that was before or after the commit.
            boolean alive;
            try {
                alive = c.isValid(2);
            } catch (SQLException | RuntimeException | AbstractMethodError x) {
                alive = false;
            }
            if (alive) throw e;
            Failure f = session.sqlFailure(e);
            throw new Failure("OUTCOME_UNKNOWN", "The connection was lost during the commit: " + f.getMessage(), f.sqlState, f.vendorCode);
        }
    }

    // ---- Running a single statement ----

    private void execute(boolean wantsKeys) throws SQLException, Failure {
        changed = 0;
        returned = null;
        keys = null;
        warnings.clear();
        String sql = (String) request.get("sql");
        boolean ask = wantsKeys && profile.driverKeys(c);
        try (PreparedStatement s = ask ? c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS) : c.prepareStatement(sql)) {
            session.running(s);
            for (int i = 0; i < sets.size(); i++) {
                try {
                    one(s, (List<?>) sets.get(i), wantsKeys);
                } catch (SQLException e) {
                    if (sets.size() == 1) throw e;
                    Failure f = session.sqlFailure(e);
                    throw new Failure(f.code, "Parameter set " + (i + 1) + " failed. " + f.getMessage(), f.sqlState, f.vendorCode);
                } catch (Failure e) {
                    throw sets.size() == 1 ? e : new Failure(e.code, "Parameter set " + (i + 1) + ": " + e.getMessage(), e.sqlState, e.vendorCode);
                }
            }
        }
    }

    private void one(PreparedStatement s, List<?> parameters, boolean wantsKeys) throws SQLException, Failure {
        Values.bind(s, parameters, profile.typedByValue());
        long n;
        if (s.execute()) {
            // The rows of RETURNING. There is one for each row that the database changed.
            if (!flag("returning") && reversible) throw new Failure("SQL_ERROR", "The change was rolled back because it returned rows, which DB MCP did not expect from this SQL");
            try (ResultSet rs = s.getResultSet()) {
                n = readReturned(rs);
            }
        } else {
            n = updateCount(s);
        }
        if (n > 0) changed += n;
        if (warnings.size() < 10) warnings.addAll(profile.warnings(c, s));
        if (wantsKeys && n > 0) readKeys(s, n);
    }

    private long readReturned(ResultSet rs) throws SQLException {
        int room = (Integer) request.get("maxRows") - (returned == null ? 0 : ((List<?>) returned.get("rows")).size());
        Map<String, Object> part = Values.read(rs, Math.max(0, room), (Integer) request.get("maxBytes"), (Integer) request.get("maxValueChars"), profile.typedByValue());
        long n = ((List<?>) part.get("rows")).size();
        if (part.get("truncatedBy") != null) {
            n++; // The row that ended the reading has already been read as well
            while (rs.next()) n++;
        }
        returned = Values.merge(returned, part);
        return n;
    }

    private void readKeys(PreparedStatement s, long n) {
        Map<String, Object> part;
        try {
            part = profile.generatedKeys(c, s, n);
        } catch (SQLException e) {
            // Only the keys are missing. The change itself is done. In products where the transaction is now broken, the later commit fails.
            part = null;
        }
        if (part == null) keysProblem = "This driver could not return the generated keys";
        else keys = Values.merge(keys, part);
    }

    static long updateCount(Statement s) throws SQLException {
        try {
            return s.getLargeUpdateCount();
        } catch (UnsupportedOperationException | AbstractMethodError | SQLFeatureNotSupportedException e) {
            return s.getUpdateCount();
        }
    }
}
