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

/** AIに見せるツールの中身。判定は Guard、変更は Changes、記録は Journal に任せる。 */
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

    /** 起動時の片付け。古い記録と、前に残った承認待ちのSQLを消す。 */
    public void cleanUp() {
        journal.purge(databases.store.settings());
        guard.cleanUp();
    }

    // ---- ツール ----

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
                        problem = describe(new DbmcpException(ErrorCode.DRIVER_NOT_INSTALLED, "ドライバ " + c.driver() + " がありません", "db-mcp driver install " + c.driver()));
                    else databases.checkApproved(e);
                } catch (DbmcpException x) {
                    problem = describe(x);
                }
            } else {
                problem = "設定に間違いがあります: " + String.join(" / ", e.problems());
            }
            m.put("usable", problem == null);
            if (problem != null) m.put("problem", problem);
            list.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("connections", list);
        if (list.isEmpty()) r.put("hint", "接続先がありません。利用者に、端末で db-mcp connection add を打つよう頼んでください");
        return r;
    }

    /** 決まった検査文だけを流すので、Askでも確認しない。 */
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

    /** スキーマや表の情報。request は、ドライバ用プロセスへの metadata の依頼。 */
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
            guard.permitRead(caller, e, Guard.Reading.fixed("表のプレビュー: " + target), record);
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
            if (sql.length() > MAX_SQL) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "SQLが長すぎます（" + MAX_SQL + "文字まで）");
            Entry e = databases.entry(connectionId);
            Set<SqlKind> kinds = SqlClassifier.classify(sql, Dialect.ofProfile(e.driver().profile()));
            record.put("kinds", kinds.stream().map(k -> k.key).toList());
            databases.checkApproved(e);
            if (!kinds.equals(Set.of(SqlKind.READ)))
                throw new DbmcpException(ErrorCode.NOT_A_READ, "読み取りではなく「" + String.join("、", kinds.stream().map(k -> k.label).toList()) + "」のSQLです");
            guard.permitRead(caller, e, new Guard.Reading(null, sql, parameters), record);
            return run(caller, e, sql, parameters, maxRowCount, record);
        });
    }

    /** 実行して取り消し、変わる行数と、変わる行の一部を返す。 */
    public Map<String, Object> previewChange(Caller caller, String connectionId, String sql, List<List<Object>> parameterSets) throws DbmcpException {
        return journal.logged(caller, connectionId, sql, record -> changes.preview(caller, connectionId, new Changes.Request(sql, parameterSets, null, null), record));
    }

    /** 変更を実行する。expectedRows は、変わるはずの行数の合計。 */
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
                throw new DbmcpException(ErrorCode.RESULT_EXPIRED, "接続先の設定が変わったので、結果 " + resultSetId + " を捨てました");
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

    // ---- 実行 ----

    private Map<String, Object> run(Caller caller, Entry e, String sql, List<Object> parameters, Integer maxRowCount, Map<String, Object> record) throws DbmcpException {
        Limits limits = e.config().limits();
        int pageRows = maxRowCount == null ? limits.maxRows() : maxRowCount;
        if (pageRows < 1 || pageRows > Limits.MAX_ROWS) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "maxRowCount は 1 から " + Limits.MAX_ROWS + " までです");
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

    /** 見つけた表の名前を引用符で囲む。AIの入力をそのままSQLに混ぜない。 */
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
        throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "この接続先では、名前を引用符で囲めないため、この表をプレビューできません: " + name);
    }

    // ---- 整形 ----

    /** 表の情報が長すぎるときは、並びの後ろを落とす。 */
    private static void fit(Map<String, Object> m, int maxChars, int offset) {
        for (String key : List.of("objects", "schemas", "columns", "routines", "referencedBy", "foreignKeys", "indexes")) {
            int size = Frames.JSON.writeValueAsString(m).length();
            if (size <= maxChars) return;
            if (!(m.get(key) instanceof List<?> list) || list.isEmpty()) continue;
            int extra = size - maxChars + 200, keep = list.size();
            while (keep > 1 && extra > 0) extra -= Frames.JSON.writeValueAsString(list.get(--keep)).length() + 1;
            m.put(key, new ArrayList<>(list.subList(0, keep)));
            if (key.equals("objects")) m.put("nextOffset", offset + keep);
            else m.put("omitted", key + " は長いので、" + list.size() + "件のうち" + keep + "件だけを返しました。search_database_objects で名前を絞ってください");
        }
    }

    /** AIに返すエラーの文。 */
    public static String describe(DbmcpException x) {
        StringBuilder b = new StringBuilder(x.code.name()).append(": ").append(x.getMessage());
        if (x.sqlState != null) b.append("（SQLSTATE ").append(x.sqlState).append("）");
        // コマンドを案内する文は「: 」で終わる。打つコマンドがなければ、伝えるだけにする。
        if (x.code.guidance.endsWith(": ") && x.command == null) b.append("\nこのことを利用者に伝えてください。");
        else b.append('\n').append(x.code.guidance);
        if (x.command != null) b.append(x.command);
        return b.toString();
    }

    @Override public void close() { databases.close(); }
}
