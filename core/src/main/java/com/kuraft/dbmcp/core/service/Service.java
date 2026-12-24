package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.Limits;
import com.kuraft.dbmcp.core.config.Permission;
import com.kuraft.dbmcp.core.log.ActivityLog;
import com.kuraft.dbmcp.core.sql.Dialect;
import com.kuraft.dbmcp.core.sql.SqlClassifier;
import com.kuraft.dbmcp.core.sql.SqlKind;
import com.kuraft.dbmcp.wire.Frames;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/** What the tools for the AI do. Leaves decisions to Guard, changes to Changes and records to Journal. */
public final class Service implements AutoCloseable {
    static final int MAX_SQL = 200_000;

    private final Databases databases;
    private final Accounts accounts;
    private final Guard guard;
    private final Journal journal;
    private final Results results;
    private final Runs runs = new Runs();
    private final Changes changes;
    public final Sessions sessions;

    public Service(Home home, Path workerJar, Clock clock) {
        this.databases = new Databases(new ConfigStore(home), workerJar);
        this.accounts = new Accounts(databases, clock);
        this.sessions = new Sessions(clock);
        this.guard = new Guard(databases, accounts, sessions);
        this.journal = new Journal(new ActivityLog(home));
        this.results = new Results(clock);
        this.changes = new Changes(databases, accounts, guard, journal, runs);
    }

    /** Cleans up at the start. Deletes old records and any SQL left over from earlier confirmations. */
    public void cleanUp() {
        journal.purge(databases.store.settings());
        guard.cleanUp();
    }

    // ---- Tools ----

    public Map<String, Object> listConnections() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Entry e : databases.store.connections().values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("connectionId", e.name());
            String problem = null;
            if (e.usable()) {
                ConnectionConfig c = e.config();
                m.put("environment", c.environment().key());
                m.put("driver", c.driver());
                Map<String, String> p = new LinkedHashMap<>();
                c.permissions().forEach((k, v) -> p.put(k.key, v.key()));
                m.put("permissions", p);
                m.put("readAccount", accounts.state(e));
                m.put("canWrite", c.write() != null && c.permissions().entrySet().stream().anyMatch(x -> x.getKey() != SqlKind.READ && x.getValue() != Permission.DENY));
                try {
                    if (e.driver() == null || !e.driver().installed(databases.store.home()))
                        problem = describe(new DbmcpException(ErrorCode.DRIVER_NOT_INSTALLED, "The driver " + c.driver() + " is missing", "db-mcp driver install " + c.driver()));
                    else databases.checkApproved(e);
                } catch (DbmcpException x) {
                    problem = describe(x);
                }
            } else {
                problem = "The settings contain mistakes: " + String.join(" / ", e.problems());
            }
            m.put("usable", problem == null);
            if (problem != null) m.put("problem", problem);
            list.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("connections", list);
        if (list.isEmpty()) r.put("hint", "There are no connections. Ask the user to type db-mcp connection add in a terminal");
        return r;
    }

    /** Runs only fixed checks, so it does not ask for confirmation even with ask. */
    public Map<String, Object> testConnection(Caller caller, String connectionId) throws DbmcpException {
        return journal.logged(caller, connectionId, null, record -> {
            Entry e = databases.approved(connectionId);
            Guard.refuseDenied(e, Set.of(SqlKind.READ), record);
            record.put("decision", "fixedCheck");
            Map<String, Object> check = accounts.checkRead(caller, e, true);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("connectionId", e.name());
            m.put("connected", true);
            for (String k : List.of("product", "productVersion", "driver", "driverVersion", "identifierQuote", "unquotedIdentifiers", "readOnlyTransaction"))
                m.put(k, check.get(k));
            m.put("readAccount", accounts.state(e));
            if (!((List<?>) check.get("findings")).isEmpty()) m.put("findings", check.get("findings"));
            return m;
        });
    }

    /** Information about schemas and tables. request is the metadata request to the driver process. */
    public Map<String, Object> metadata(Caller caller, String connectionId, String action, Map<String, Object> request) throws DbmcpException {
        return journal.logged(caller, connectionId, null, record -> {
            Entry e = databases.approved(connectionId);
            record.put("target", action);
            guard.permitRead(caller, e, Guard.Reading.fixed(action), record);
            Map<String, Object> message = new LinkedHashMap<>(request);
            message.put("type", "metadata");
            Map<String, Object> reply = new LinkedHashMap<>(databases.read(caller, e, message));
            reply.remove("type");
            reply.remove("id");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("connectionId", e.name());
            m.putAll(reply);
            fit(m, e.config().limits().maxResultChars(), request.get("offset") instanceof Integer i ? i : 0);
            return m;
        });
    }

    public Map<String, Object> preview(Caller caller, String connectionId, String databaseName, String schemaName, String tableName, Integer maxRowCount)
            throws DbmcpException {
        return journal.logged(caller, connectionId, null, record -> {
            Entry e = databases.approved(connectionId);
            String target = String.join(".", Stream.of(databaseName, schemaName, tableName).filter(Objects::nonNull).toList());
            record.put("target", target);
            guard.permitRead(caller, e, Guard.Reading.fixed("Table preview: " + target), record);
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("type", "metadata");
            request.put("what", "locate");
            request.put("databaseName", databaseName);
            request.put("schemaName", schemaName);
            request.put("objectName", tableName);
            String sql = "SELECT * FROM " + qualified(databases.read(caller, e, request), databaseName != null);
            record.put("sql", sql);
            return run(caller, e, sql, List.of(), maxRowCount, record);
        });
    }

    public Map<String, Object> query(Caller caller, String connectionId, String sql, List<Object> parameters, Integer maxRowCount) throws DbmcpException {
        return journal.logged(caller, connectionId, sql, record -> {
            if (sql.length() > MAX_SQL) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "The SQL is too long (up to " + MAX_SQL + " characters)");
            Entry e = databases.entry(connectionId);
            Set<SqlKind> kinds = SqlClassifier.classify(sql, Dialect.ofProfile(e.driver().profile()));
            record.put("kinds", kinds.stream().map(k -> k.key).toList());
            databases.checkApproved(e);
            if (!kinds.equals(Set.of(SqlKind.READ)))
                throw new DbmcpException(ErrorCode.NOT_A_READ, "This SQL is not a read. Its kind: " + String.join(", ", kinds.stream().map(k -> k.label).toList()));
            guard.permitRead(caller, e, new Guard.Reading(null, sql, parameters), record);
            return run(caller, e, sql, parameters, maxRowCount, record);
        });
    }

    /** Runs the change and rolls it back, then returns the row count and some of the affected rows. */
    public Map<String, Object> previewChange(Caller caller, String connectionId, String sql, List<List<Object>> parameterSets) throws DbmcpException {
        return journal.logged(caller, connectionId, sql, record -> changes.preview(caller, connectionId, new Changes.Request(sql, parameterSets, null, null), record));
    }

    /** Runs a change. expectedRows is the total number of rows that should change. */
    public Map<String, Object> change(Caller caller, String connectionId, String sql, List<List<Object>> parameterSets, String reason, Integer expectedRows)
            throws DbmcpException {
        return journal.logged(caller, connectionId, sql, record -> {
            record.put("reason", reason);
            return changes.execute(caller, connectionId, new Changes.Request(sql, parameterSets, reason, expectedRows == null ? null : expectedRows.longValue()), record);
        });
    }

    public Map<String, Object> fetch(Caller caller, String resultSetId, int offset) throws DbmcpException {
        return journal.logged(caller, null, null, record -> {
            Results.Held h = results.find(resultSetId, caller.session());
            record.put("connection", h.connection());
            record.put("target", resultSetId);
            Entry e = databases.approved(h.connection());
            if (!Approvals.fingerprint(e).equals(h.fingerprint())) {
                results.drop(resultSetId);
                throw new DbmcpException(ErrorCode.RESULT_EXPIRED, "The connection's settings have changed, so result " + resultSetId + " was discarded");
            }
            Map<String, Object> m = results.page(h, offset, e.config().limits());
            record.put("rows", ((List<?>) m.get("rows")).size());
            return m;
        });
    }

    public Map<String, Object> recentQueries(String connectionId) throws DbmcpException {
        databases.entry(connectionId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connectionId", connectionId);
        m.put("queries", runs.list(connectionId));
        return m;
    }

    public Map<String, Object> cancel(Caller caller, String sessionId) throws DbmcpException {
        return journal.logged(caller, null, null, record -> {
            record.put("target", sessionId);
            return runs.stop(sessionId);
        });
    }

    // ---- Running ----

    private Map<String, Object> run(Caller caller, Entry e, String sql, List<Object> parameters, Integer maxRowCount, Map<String, Object> record) throws DbmcpException {
        Limits limits = e.config().limits();
        int pageRows = maxRowCount == null ? limits.maxRows() : maxRowCount;
        if (pageRows < 1 || pageRows > Limits.MAX_ROWS) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "maxRowCount must be from 1 to " + Limits.MAX_ROWS);
        Runs.Run run = runs.start(e.name(), sql, caller.cancellation());
        record.put("queryId", run.id);
        try {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("type", "query");
            request.put("sql", sql);
            request.put("parameters", parameters);
            request.put("maxRows", Limits.MAX_ROWS);
            request.put("maxBytes", Frames.MAX_BYTES);
            request.put("maxValueChars", 10_000);
            Map<String, Object> reply = databases.call(caller, e, Use.READ, request, run::running);
            Results.Held held = results.hold(caller.session(), e.name(), e.config().environment().key(), Approvals.fingerprint(e), reply, pageRows);
            Map<String, Object> m = results.page(held, 0, limits);
            if (!m.containsKey("nextOffset")) results.drop(held.id());
            m.put("elapsedMs", run.elapsed());
            if (reply.get("warnings") instanceof List<?> w && !w.isEmpty()) m.put("warnings", new ArrayList<>(w));
            run.finished(((List<?>) reply.get("rows")).size());
            record.put("rows", ((List<?>) m.get("rows")).size());
            return m;
        } catch (DbmcpException x) {
            run.failed(x.code);
            throw x;
        } catch (RuntimeException x) {
            run.failed(ErrorCode.INTERNAL_ERROR);
            throw x;
        }
    }

    /** Quotes the name of the table that was found. Never puts the AI's input into the SQL as it is. */
    private static String qualified(Map<String, Object> found, boolean databaseGiven) throws DbmcpException {
        String quote = (String) found.get("identifierQuote");
        String database = (String) found.get("databaseName"), schema = (String) found.get("schemaName");
        StringBuilder b = new StringBuilder();
        if (database != null && Boolean.TRUE.equals(found.get("catalogInSelect")) && ".".equals(found.get("catalogSeparator")) && (databaseGiven || schema == null))
            b.append(quoted(database, quote)).append('.');
        if (schema != null) b.append(quoted(schema, quote)).append('.');
        return b.append(quoted((String) found.get("name"), quote)).toString();
    }

    private static String quoted(String name, String quote) throws DbmcpException {
        if (quote != null) {
            String close = quote.equals("[") ? "]" : quote;
            return quote + name.replace(close, close + close) + close;
        }
        if (name.matches("[A-Za-z_][A-Za-z0-9_]*")) return name;
        throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "This table cannot be previewed, because names cannot be quoted on this connection: " + name);
    }

    // ---- Formatting ----

    /** If the table information is too long, drops the end of its lists. */
    @SuppressWarnings("unchecked")
    private static void fit(Map<String, Object> m, int maxChars, int offset) {
        if (m.get("descriptions") instanceof List<?> all) {
            fitDescriptions(m, (List<Map<String, Object>>) all, maxChars);
            return;
        }
        // A long view or enum must not push out the columns.
        cutDefinition(m, maxChars, maxChars / 4);
        cutAllowedValues(m, maxChars, maxChars / 4);
        for (String key : List.of("objects", "schemas", "columns", "routines", "referencedBy", "foreignKeys", "indexes", "checkConstraints")) {
            int size = Frames.JSON.writeValueAsString(m).length();
            if (size <= maxChars) return;
            if (!(m.get(key) instanceof List<?> list) || list.isEmpty()) continue;
            int extra = size - maxChars + 200, keep = list.size();
            while (keep > 1 && extra > 0) extra -= Frames.JSON.writeValueAsString(list.get(--keep)).length() + 1;
            m.put(key, new ArrayList<>(list.subList(0, keep)));
            if (key.equals("objects")) m.put("nextOffset", offset + keep);
            else m.merge("omitted", key + " was too long, so only " + keep + " of " + list.size() + " are included. Narrow it down by name with search_database_objects", (a, b) -> a + ". " + b);
        }
        cutAllowedValues(m, maxChars, 0);
        cutDefinition(m, maxChars, 1);
    }

    /** Shortens the definition as far as needed, but not below atLeast characters. */
    private static void cutDefinition(Map<String, Object> m, int maxChars, int atLeast) {
        int extra = Frames.JSON.writeValueAsString(m).length() - maxChars;
        if (extra > 0 && m.get("definition") instanceof String text) m.put("definition", Text.cut(text, Math.max(text.length() - extra - 1, atLeast)));
    }

    /** Shortens the longest lists of values as far as needed, while all of them together take more than atLeast characters. */
    private static void cutAllowedValues(Map<String, Object> m, int maxChars, int atLeast) {
        if (!(m.get("allowedValues") instanceof Map<?, ?> all)) return;
        int most = all.values().stream().mapToInt(v -> ((List<?>) v).size()).max().orElse(0);
        Object before = m.get("omitted");
        while (most > 1 && Frames.JSON.writeValueAsString(m).length() > maxChars && Frames.JSON.writeValueAsString(m.get("allowedValues")).length() > atLeast) {
            most -= Math.max(most / 10, 1);
            Map<Object, List<?>> kept = new LinkedHashMap<>();
            List<String> cut = new ArrayList<>();
            for (Map.Entry<?, ?> column : all.entrySet()) {
                List<?> values = (List<?>) column.getValue();
                if (values.size() > most) cut.add(String.valueOf(column.getKey()));
                kept.put(column.getKey(), new ArrayList<>(values.subList(0, Math.min(values.size(), most))));
            }
            m.put("allowedValues", kept);
            m.put("omitted", (before == null ? "" : before + ". ") + "allowedValues was too long, so only the first values are included for: " + String.join(", ", cut));
        }
    }

    /** Keeps as many whole descriptions as fit, and says which ones are missing. */
    private static void fitDescriptions(Map<String, Object> m, List<Map<String, Object>> all, int maxChars) {
        if (Frames.JSON.writeValueAsString(m).length() <= maxChars) return;
        int most = maxChars - Math.min(1000, maxChars / 4), room = most, keep = 0; // leaves space for the names of the missing ones
        while (keep < all.size() && (room -= Frames.JSON.writeValueAsString(all.get(keep)).length() + 1) >= 0) keep++;
        List<Map<String, Object>> kept = new ArrayList<>(all.subList(0, Math.max(keep, 1)));
        if (keep == 0) {
            Map<String, Object> first = new LinkedHashMap<>(all.getFirst());
            fit(first, most, 0);
            kept.set(0, first);
        }
        m.put("descriptions", kept);
        if (kept.size() < all.size())
            m.put("omitted", "The descriptions were too long. Ask again for: " + String.join(", ", all.subList(kept.size(), all.size()).stream().map(Service::nameOf).toList()));
    }

    private static String nameOf(Map<?, ?> description) {
        if (description.get("routines") instanceof List<?> l && l.getFirst() instanceof Map<?, ?> routine) return nameOf(routine);
        Object owner = description.get("schemaName") != null ? description.get("schemaName") : description.get("databaseName");
        return (owner == null ? "" : owner + ".") + description.get("name");
    }

    /** The error text to return to the AI. */
    public static String describe(DbmcpException x) {
        StringBuilder b = new StringBuilder(x.code.name()).append(": ").append(x.getMessage());
        if (x.sqlState != null) b.append(" (SQLSTATE ").append(x.sqlState).append(")");
        // Guidance that names a command ends with ": ". If there is no command to type, only say to tell the user.
        if (x.code.guidance.endsWith(": ") && x.command == null) b.append("\nTell the user about this.");
        else b.append('\n').append(x.code.guidance);
        if (x.command != null) b.append(x.command);
        return b.toString();
    }

    @Override public void close() { databases.close(); }
}
