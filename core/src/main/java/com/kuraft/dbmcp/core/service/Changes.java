package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.config.Limits;
import com.kuraft.dbmcp.core.config.Permission;
import com.kuraft.dbmcp.core.sql.ChangeTargets;
import com.kuraft.dbmcp.core.sql.Dialect;
import com.kuraft.dbmcp.core.sql.SqlClassifier;
import com.kuraft.dbmcp.core.sql.SqlClassifier.Statement;
import com.kuraft.dbmcp.core.sql.SqlKind;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Previews and runs changes. Commits only if the row count matches the expected count, the limit and the count that was confirmed. */
final class Changes {
    private static final int MAX_SETS = 1000;
    /** The number of affected rows to show in a preview. */
    private static final int SAMPLE = 5;

    private final Databases databases;
    private final Accounts accounts;
    private final Guard guard;
    private final Journal journal;
    private final Runs runs;
    private final Mismatches mismatches = new Mismatches();

    Changes(Databases databases, Accounts accounts, Guard guard, Journal journal, Runs runs) {
        this.databases = databases;
        this.accounts = accounts;
        this.guard = guard;
        this.journal = journal;
        this.runs = runs;
    }

    /** A change received from the AI. parameterSets holds the sets of parameters when the same SQL is repeated. */
    record Request(String sql, List<List<Object>> parameterSets, String reason, Long expectedRows) {}

    /** A change whose permission has been decided. kinds are the kinds whose permissions apply. */
    private record Plan(Caller caller, Entry e, Request request, Statement statement, ChangeTargets targets, Set<SqlKind> kinds, boolean reversible, Map<String, Object> record) {
        /** Whether the database returns the number of changed rows. */
        boolean counted() { return kind(statement).equals("data"); }

        /** Whether it can empty whole tables. The database does not return the number of rows, so they are counted first. */
        boolean empties() { return statement.truncate() || statement.drop(); }

        /** Whether it is possible to find out beforehand what only running it would tell. Even without a rollback, the rows to delete can be counted. */
        boolean canTry() { return reversible || empties(); }

        int maxChanged() { return e.config().limits().maxChangedRows(); }
    }

    private static String kind(Statement s) { return s.kinds().contains(SqlKind.SCHEMA) ? "schema" : s.truncate() ? "truncate" : "data"; }

    Map<String, Object> preview(Caller caller, String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        Plan p = plan(caller, connectionId, q, record);
        // It is rolled back, so this does not ask for confirmation even with ask. With deny, previews are refused too.
        record.put("decision", permission(p) == Permission.ALLOW ? "allow" : "preview");
        if (!p.reversible) throw new DbmcpException(ErrorCode.PREVIEW_UNAVAILABLE, "DB MCP cannot confirm that this change can be rolled back on this connection");
        // Row contents are shown only for connections that can be read without confirmation.
        boolean sample = p.targets.matched() != null && guard.readsFreely(caller, p.e);
        Map<String, Object> request = request(p);
        request.put("sampleRows", sample ? SAMPLE : 0);
        ChangeReply reply = run(p, request);
        mismatches.previewed(connectionId, q);

        Map<String, Object> m = head(p, reply);
        m.put("committed", false);
        if (reply.sample() != null) {
            m.put("sampleColumns", reply.sample().get("columns"));
            m.put("sampleRows", reply.sample().get("rows"));
            m.put("notice", Results.NOTICE.replaceFirst("^rows", "sampleRows"));
        }
        String note = "The change was run and then rolled back. The data has not changed";
        if (reply.affected() > p.maxChanged()) note = "This is over the limit of " + Text.rows(p.maxChanged()) + ", so it cannot be run as it is";
        else if (p.counted()) note += reply.sample() != null
                ? ". sampleRows shows some of the affected rows with their values before the change. If they are all rows you want to change and the row count is also as intended, call execute_sql_change with that count in expectedRowCount"
                : ". To check the contents of the affected rows, run a SELECT with the same conditions in execute_sql_query. If they are as intended, call execute_sql_change with that row count in expectedRowCount";
        m.put("note", note);
        return m;
    }

    Map<String, Object> execute(Caller caller, String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        Plan p = plan(caller, connectionId, q, record);
        if (p.counted() && q.expectedRows == null)
            throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "expectedRowCount is required. Give the number of rows that should change. If you do not know it, you can check with preview_sql_change");
        if (!p.reversible && q.parameterSets.size() > 1)
            throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "queryParameterSets cannot be used because this change cannot be rolled back. A failure halfway would leave only part of it. Run one set at a time with queryParameters");
        mismatches.check(connectionId, q);

        Map<String, Object> request = request(p);
        if (permission(p) == Permission.ALLOW) record.put("decision", "allow");
        else {
            ChangeReply approved = ask(p);
            // If the count differs from what the person saw, do not commit.
            if (approved != null) {
                request.put("approvedOtherRows", approved.otherRows());
                request.put("approvedEmptiedRows", approved.emptiedRows());
            }
            request.put("unknownIsApproved", true);
        }
        ChangeReply reply = commit(p, request);

        Map<String, Object> m = head(p, reply);
        m.put("committed", true);
        if (!p.reversible) {
            m.put("note", "This change cannot be rolled back, so it was committed" + (p.counted() ? " without checking the row count" : " for good")
                    + (p.counted() && !q.expectedRows.equals(reply.affected()) ? ". The count differs from the expected " + Text.rows(q.expectedRows) + ". Tell the user about this" : ""));
        }
        reply.addRows(m);
        return m;
    }

    // ---- Deciding ----

    private Plan plan(Caller caller, String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        if (q.sql.length() > Service.MAX_SQL) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "The SQL is too long (up to " + Service.MAX_SQL + " characters)");
        if (q.parameterSets.size() > MAX_SETS) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "queryParameterSets can have up to " + MAX_SETS + " sets");
        Entry e = databases.entry(connectionId);
        Dialect dialect = Dialect.ofProfile(e.driver().profile());
        Statement st = SqlClassifier.read(q.sql, dialect);
        record.put("kinds", st.kinds().stream().map(k -> k.key).toList());
        databases.checkApproved(e);
        if (st.kinds().equals(Set.of(SqlKind.READ))) throw new DbmcpException(ErrorCode.NOT_A_CHANGE, "This SQL is a read");
        if (kind(st).equals("data") && !st.single())
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "The number of rows to change cannot be checked, because the statement has two or more changes or a change inside WITH. Split it into statements with one change each");
        // Refuse kinds that may not be written before connecting. Anything stricter because of a missing rollback is added later.
        Set<SqlKind> kinds = EnumSet.copyOf(st.kinds());
        if (st.returning()) kinds.add(SqlKind.READ);
        Guard.refuseDenied(e, kinds, record);
        if (e.config().write() == null)
            throw new DbmcpException(ErrorCode.WRITE_ACCOUNT_MISSING, "Connection " + e.name() + " has no settings for writing", "db-mcp connection write " + e.name());
        boolean reversible = accounts.reversible(caller, e, kind(st));
        if (!reversible && kinds.remove(SqlKind.CHANGE)) kinds.add(SqlKind.RISKY_CHANGE);
        Guard.refuseDenied(e, kinds, record);
        record.put("reversible", reversible);
        return new Plan(caller, e, q, st, ChangeTargets.read(q.sql, dialect), kinds, reversible, record);
    }

    private static Permission permission(Plan p) {
        return p.kinds.stream().anyMatch(k -> Guard.permission(p.e, k) == Permission.ASK) ? Permission.ASK : Permission.ALLOW;
    }

    // ---- Confirming ----

    /** Tries the change first to get the row count, then asks the person. Returns the count shown in the form. Null if it did not ask or could not try. */
    private ChangeReply ask(Plan p) throws DbmcpException {
        String fingerprint = Approvals.fingerprint(p.e);
        Set<SqlKind> wanted = EnumSet.noneOf(SqlKind.class);
        for (SqlKind k : p.kinds) if (Guard.permission(p.e, k) == Permission.ASK) wanted.add(k);
        if (guard.granted(p.caller, p.e, wanted, fingerprint)) {
            p.record.put("decision", "session");
            return null;
        }
        guard.requireForm(p.caller, p.record);
        ChangeReply tried = null;
        if (p.canTry()) {
            // Do not bother a person with wrong SQL or a change whose count does not match.
            Map<String, Object> request = request(p);
            addLimits(p, request);
            request.put("unknownIsApproved", true);
            tried = run(p, request);
        }
        String action = p.statement.kinds().contains(SqlKind.SCHEMA) ? "Change schema" : p.statement.truncate() ? "Delete all rows" : "Change data";
        if (tried != null && !tried.count().isEmpty()) action += ". " + tried.count();
        if (!p.reversible) action += ". Cannot undo" + (tried == null && !p.kinds.contains(SqlKind.SCHEMA) ? ". Row count unknown" : "");
        guard.ask(p.caller, p.e, new Guard.Question(wanted, action, null, p.request.sql, p.request.parameterSets, p.request.reason,
                tried == null ? List.of() : tried.warnings()), fingerprint, p.record);
        return tried;
    }

    // ---- Running ----

    /** The request to the driver process. As it is, this does not commit. */
    private static Map<String, Object> request(Plan p) {
        Limits limits = p.e.config().limits();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "change");
        m.put("sql", p.request.sql);
        m.put("parameterSets", p.request.parameterSets);
        m.put("kind", kind(p.statement));
        m.put("reversible", p.reversible);
        m.put("commit", false);
        m.put("returning", p.statement.returning());
        m.put("empties", p.empties());
        m.put("emptiedNames", p.targets.emptied());
        ChangeTargets.MatchedRows matched = p.targets.matched();
        if (matched != null) m.put("matched", Map.of("sql", matched.sql(), "parameters", matched.parameters(), "joined", matched.joined()));
        m.put("maxRows", limits.maxRows());
        m.put("maxBytes", limits.maxResultChars() / 2);
        m.put("maxValueChars", limits.maxValueChars());
        return m;
    }

    private static void addLimits(Plan p, Map<String, Object> request) {
        request.put("expectedRows", p.request.expectedRows);
        request.put("maxChangedRows", p.maxChanged());
    }

    private ChangeReply commit(Plan p, Map<String, Object> request) throws DbmcpException {
        addLimits(p, request);
        request.put("commit", true);
        request.put("generatedKeys", p.statement.values() && !p.statement.returning());
        p.record.remove("committed"); // From trying it before the confirmation. From here on, nothing is written until the result is known
        Path values = journal.beforeChange(p.e, p.record, p.request.parameterSets);
        if (values != null) request.put("valuesFile", values.toString());
        boolean keep = false;
        try {
            ChangeReply reply = run(p, request);
            keep = true;
            reply.recordSavedRows(p.record);
            return reply;
        } catch (DbmcpException x) {
            // Keep the file if something may have changed.
            keep = x.code == ErrorCode.OUTCOME_UNKNOWN || !p.reversible;
            throw x;
        } finally {
            if (keep && values != null) p.record.put("valuesFile", databases.store.home().root().relativize(values).toString().replace('\\', '/'));
            else journal.discard(values);
        }
    }

    /** Runs the change. If it was rolled back because of the expected count or the limit, throws an error. */
    private ChangeReply run(Plan p, Map<String, Object> request) throws DbmcpException {
        boolean commit = Boolean.TRUE.equals(request.get("commit"));
        Runs.Run run = runs.start(p.e.name(), p.request.sql, p.caller.cancellation());
        p.record.put("queryId", run.id);
        try {
            ChangeReply reply = new ChangeReply(call(p, request, commit, run));
            run.finished((int) Math.min(Integer.MAX_VALUE, reply.affected()));
            reply.record(p.record);
            if (reply.stopped() != null) throw stopped(p, reply);
            return reply;
        } catch (DbmcpException x) {
            run.failed(x.code);
            throw x;
        } catch (RuntimeException x) {
            run.failed(ErrorCode.INTERNAL_ERROR);
            throw x;
        }
    }

    private DbmcpException stopped(Plan p, ChangeReply reply) {
        return switch (reply.stopped()) {
            case "expected" -> {
                mismatches.stopped(p.e.name(), p.request);
                yield new DbmcpException(ErrorCode.ROW_COUNT_MISMATCH, "Expected " + Text.rows(p.request.expectedRows) + ", but the actual count was " + reply.count());
            }
            case "approved" -> new DbmcpException(ErrorCode.APPROVED_COUNT_CHANGED, "The count changed after the user confirmed it. Current count: " + reply.count());
            case "limit" -> new DbmcpException(ErrorCode.TOO_MANY_ROWS, "The change is over the limit of " + Text.rows(p.maxChanged()) + ": " + reply.count());
            case "unknown" -> new DbmcpException(ErrorCode.ROW_COUNT_UNKNOWN, "The rows to delete cannot be counted. Either the write account cannot read the table, or the SQL does not show the table's name");
            default -> throw new IllegalStateException("Unknown reason: " + reply.stopped());
        };
    }

    private Map<String, Object> call(Plan p, Map<String, Object> request, boolean commit, Runs.Run run) throws DbmcpException {
        boolean[] died = {false}, sent = {false};
        try {
            return databases.use(p.e, Use.WRITE, w -> {
                try {
                    return w.call(request, Databases.timeout(p.e), p.caller.cancellation(), () -> {
                        sent[0] = true;
                        run.running();
                    });
                } catch (DbmcpException x) {
                    died[0] = !w.isAlive();
                    throw x;
                }
            });
        } catch (DbmcpException x) {
            if (x.code == ErrorCode.PREVIEW_UNAVAILABLE) accounts.forgetReversible(p.e); // A table's definition changed after the check
            if (commit && !sent[0]) p.record.put("committed", false);
            if (!commit || !sent[0] || x.code == ErrorCode.OUTCOME_UNKNOWN) throw x;
            if (died[0]) throw new DbmcpException(ErrorCode.OUTCOME_UNKNOWN, "The driver process ended before its reply arrived (" + x.getMessage() + ")");
            if (p.reversible) p.record.put("committed", false);
            String now = p.reversible ? ". The change was not committed" : ". This change cannot be rolled back, so part of it may have taken effect";
            throw new DbmcpException(x.code, x.getMessage() + now, x.command, x.sqlState, x.vendorCode);
        }
    }

    private static Map<String, Object> head(Plan p, ChangeReply reply) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connectionId", p.e.name());
        m.put("environment", p.e.config().environment().key());
        reply.addCounts(m);
        return m;
    }
}
