package dbmcp.core.service;

import dbmcp.core.DbmcpException;
import dbmcp.core.ErrorCode;
import dbmcp.core.config.Approvals;
import dbmcp.core.config.ConfigStore;
import dbmcp.core.config.ConfigStore.Entry;
import dbmcp.core.config.ConnectionConfig;
import dbmcp.core.config.ConnectionConfig.Use;
import dbmcp.core.config.Home;
import dbmcp.core.config.Limits;
import dbmcp.core.config.Permission;
import dbmcp.core.config.SecureFiles;
import dbmcp.core.log.ActivityLog;
import dbmcp.core.secret.Key;
import dbmcp.core.secret.Secrets;
import dbmcp.core.sql.Dialect;
import dbmcp.core.sql.SqlClassifier;
import dbmcp.core.sql.SqlKind;
import dbmcp.core.worker.WorkerPool;
import dbmcp.core.worker.WorkerProcess;
import dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/** ツールの中身。権限を判定し、必要なら人に確認してから、読み取りを実行して記録する。 */
public final class Service implements AutoCloseable {
    /** 権限の検査をやり直すまでの時間。DBの側で権限が変わることがあるため。 */
    private static final Duration RECHECK = Duration.ofMinutes(30);
    static final int MAX_SQL = 200_000;

    private final ConfigStore store;
    private final Home home;
    private final Approvals approvals;
    private final WorkerPool pool;
    private final ActivityLog log;
    private final Clock clock;
    private final Results results;
    final Runs runs = new Runs();
    private final Changes changes = new Changes(this);
    public final Sessions sessions;
    private final ReentrantLock form = new ReentrantLock(true);
    private final Map<String, Verified> verified = new HashMap<>();
    private final Map<String, Verified> writeChecks = new HashMap<>();

    private record Verified(String fingerprint, Map<String, Object> check, Instant at) {}

    /** 1回の呼び出し。session は、フックの知らせがなければ null。 */
    public record Caller(String tool, String session, Approver approver) {}

    public Service(Home home, Path workerJar, Clock clock) {
        this.home = home;
        this.store = new ConfigStore(home);
        this.approvals = new Approvals(home);
        this.pool = new WorkerPool(home, workerJar, new Secrets(store), Duration.ofSeconds(30));
        this.log = new ActivityLog(home);
        this.clock = clock;
        this.results = new Results(clock);
        this.sessions = new Sessions(clock);
    }

    /** 起動時の片付け。古い記録と、前に残った承認待ちのSQLを消す。 */
    public void cleanUp() {
        log.purge(store.settings().logKeepDays());
        try (DirectoryStream<Path> files = Files.newDirectoryStream(home.pending(), "*.sql")) {
            for (Path f : files)
                if (Files.getLastModifiedTime(f).toInstant().isBefore(Instant.now().minus(1, ChronoUnit.HOURS))) Files.deleteIfExists(f);
        } catch (IOException e) {
            // 残っていても動きには影響しない。
        }
    }

    // ---- ツール ----

    public Map<String, Object> listConnections() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Entry e : store.connections().values()) {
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
                m.put("readAccount", accountState(e));
                m.put("canWrite", c.write() != null && c.permissions().entrySet().stream().anyMatch(x -> x.getKey() != SqlKind.READ && x.getValue() != Permission.DENY));
                try {
                    if (e.driver() == null || !e.driver().installed(home))
                        problem = describe(new DbmcpException(ErrorCode.DRIVER_NOT_INSTALLED, "ドライバ " + c.driver() + " がありません", "dbmcp driver install " + c.driver()));
                    else approvals.check(key(), e);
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
        if (list.isEmpty()) r.put("hint", "接続先がありません。利用者に、端末で dbmcp connection add を打つよう頼んでください");
        return r;
    }

    /** 決まった検査文だけを流すので、Askでも確認しない。 */
    public Map<String, Object> testConnection(Caller caller, String connectionId) throws DbmcpException {
        return logged(caller, connectionId, null, record -> {
            Entry e = approvedEntry(connectionId);
            if (e.config().permissions().get(SqlKind.READ) == Permission.DENY) throw denied(e, SqlKind.READ);
            record.put("decision", "fixedCheck");
            Map<String, Object> check = verify(e, true);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("connectionId", e.name());
            m.put("connected", true);
            for (String k : List.of("product", "productVersion", "driver", "driverVersion", "identifierQuote", "unquotedIdentifiers", "readOnlyTransaction"))
                m.put(k, check.get(k));
            m.put("readAccount", accountState(e));
            if (!((List<?>) check.get("findings")).isEmpty()) m.put("findings", check.get("findings"));
            return m;
        });
    }

    /** スキーマや表の情報。request は、ドライバ用プロセスへの metadata の依頼。 */
    public Map<String, Object> metadata(Caller caller, String connectionId, String action, Map<String, Object> request) throws DbmcpException {
        return logged(caller, connectionId, null, record -> {
            Entry e = approvedEntry(connectionId);
            record.put("target", action);
            permitRead(caller, e, record, action, null, null);
            Map<String, Object> message = new LinkedHashMap<>(request);
            message.put("type", "metadata");
            Map<String, Object> reply = new LinkedHashMap<>(read(e, message, null));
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
        return logged(caller, connectionId, null, record -> {
            Entry e = approvedEntry(connectionId);
            String target = String.join(".", java.util.stream.Stream.of(databaseName, schemaName, tableName).filter(java.util.Objects::nonNull).toList());
            record.put("target", target);
            permitRead(caller, e, record, "表のプレビュー: " + target, null, null);
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("type", "metadata");
            request.put("what", "locate");
            request.put("databaseName", databaseName);
            request.put("schemaName", schemaName);
            request.put("objectName", tableName);
            String sql = "SELECT * FROM " + qualified(read(e, request, null), databaseName != null);
            record.put("sql", sql);
            return run(e, sql, List.of(), maxRowCount, record);
        });
    }

    public Map<String, Object> query(Caller caller, String connectionId, String sql, List<Object> parameters, Integer maxRowCount) throws DbmcpException {
        return logged(caller, connectionId, sql, record -> {
            if (sql.length() > MAX_SQL) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "SQLが長すぎます（" + MAX_SQL + "文字まで）");
            Entry e = store.connection(connectionId);
            Set<SqlKind> kinds = SqlClassifier.classify(sql, Dialect.ofProfile(e.driver().profile()));
            record.put("kinds", kinds.stream().map(k -> k.key).toList());
            approvals.check(key(), e);
            if (!kinds.equals(Set.of(SqlKind.READ)))
                throw new DbmcpException(ErrorCode.NOT_A_READ, "読み取りではなく「" + String.join("、", kinds.stream().map(k -> k.label).toList()) + "」のSQLです");
            permitRead(caller, e, record, null, sql, parameters);
            return run(e, sql, parameters, maxRowCount, record);
        });
    }

    /** 実行して取り消し、件数だけを返す。 */
    public Map<String, Object> previewChange(Caller caller, String connectionId, String sql, List<List<Object>> parameterSets) throws DbmcpException {
        return logged(caller, connectionId, sql, record -> changes.preview(caller, connectionId, new Changes.Request(sql, parameterSets, null, null), record));
    }

    /** 変更を実行する。expectedRows は、変わるはずの行数の合計。 */
    public Map<String, Object> change(Caller caller, String connectionId, String sql, List<List<Object>> parameterSets, String reason, Integer expectedRows)
            throws DbmcpException {
        return logged(caller, connectionId, sql, record -> {
            record.put("reason", reason);
            return changes.execute(caller, connectionId, new Changes.Request(sql, parameterSets, reason, expectedRows), record);
        });
    }

    public Map<String, Object> fetch(Caller caller, String resultSetId, int offset) throws DbmcpException {
        return logged(caller, null, null, record -> {
            Results.Held h = results.find(resultSetId);
            record.put("connection", h.connection());
            record.put("target", resultSetId);
            Entry e = approvedEntry(h.connection());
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
        store.connection(connectionId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connectionId", connectionId);
        m.put("queries", runs.list(connectionId));
        return m;
    }

    public Map<String, Object> cancel(Caller caller, String sessionId) throws DbmcpException {
        return logged(caller, null, null, record -> {
            record.put("target", sessionId);
            return runs.stop(sessionId);
        });
    }

    // ---- 実行 ----

    private Map<String, Object> run(Entry e, String sql, List<Object> parameters, Integer maxRowCount, Map<String, Object> record) throws DbmcpException {
        Limits limits = e.config().limits();
        int pageRows = maxRowCount == null ? limits.maxRows() : maxRowCount;
        if (pageRows < 1 || pageRows > Limits.MAX_ROWS) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "maxRowCount は 1 から " + Limits.MAX_ROWS + " までです");
        Runs.Run run = runs.start(e.name(), sql);
        record.put("queryId", run.id);
        try {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("type", "query");
            request.put("sql", sql);
            request.put("parameters", parameters);
            request.put("maxRows", Limits.MAX_ROWS);
            request.put("maxBytes", Frames.MAX_BYTES);
            request.put("maxValueChars", 10_000);
            run.checkStopped();
            Map<String, Object> reply = read(e, request, run::running);
            Results.Held held = results.hold(e.name(), e.config().environment().key(), Approvals.fingerprint(e), reply, pageRows);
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

    private Map<String, Object> read(Entry e, Map<String, Object> request, WorkerProcess.Listener listener) throws DbmcpException {
        Duration timeout = Duration.ofSeconds(e.config().limits().timeoutSeconds());
        return call(e, Use.READ, w -> w.call(request, timeout, listener));
    }

    Map<String, Object> call(Entry e, Use use, WorkerPool.Work<Map<String, Object>> work) throws DbmcpException {
        try {
            return pool.use(e, use, work);
        } catch (DbmcpException x) {
            if (x.command != null) throw x;
            if (x.code == ErrorCode.CONNECTION_FAILED) throw x.withCommand("dbmcp doctor " + e.name());
            if (x.code == ErrorCode.DRIVER_NOT_INSTALLED) throw x.withCommand("dbmcp driver install " + e.config().driver());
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

    // ---- 権限 ----

    private Key key() throws DbmcpException { return Key.load(store.settings().keyFile()); }

    private Entry approvedEntry(String connectionId) throws DbmcpException {
        Entry e = store.connection(connectionId);
        approvals.check(key(), e);
        return e;
    }

    Entry entry(String connectionId) throws DbmcpException { return store.connection(connectionId); }

    void checkApproved(Entry e) throws DbmcpException { approvals.check(key(), e); }

    Approvals.WriteTest writeTest(Entry e) throws DbmcpException { return approvals.writeTest(key(), e); }

    static DbmcpException denied(Entry e, SqlKind kind) {
        return new DbmcpException(ErrorCode.NOT_PERMITTED, "接続先 " + e.name() + " では「" + kind.label + "」が禁止されています");
    }

    /** 読み取りをしてよいか。sql が null なら、表の情報など決まった読み取り。 */
    private void permitRead(Caller caller, Entry e, Map<String, Object> record, String action, String sql, List<Object> parameters) throws DbmcpException {
        Permission p = e.config().permissions().get(SqlKind.READ);
        if (p == Permission.DENY) {
            record.put("decision", "deny");
            throw denied(e, SqlKind.READ);
        }
        boolean lowered = false;
        if (p == Permission.ALLOW && !e.config().read().allowUnverified() && !"verified".equals(accountStateChecked(e))) {
            p = Permission.ASK;
            lowered = true;
        }
        if (p == Permission.ALLOW) {
            record.put("decision", "allow");
            return;
        }
        String fingerprint = Approvals.fingerprint(e);
        if (granted(caller, e, Set.of(SqlKind.READ), fingerprint)) {
            record.put("decision", "session");
            return;
        }
        requireForm(caller, record);
        // 間違ったSQLのために人を呼ばない。
        if (sql != null && canPrepare(e)) read(e, Map.of("type", "prepare", "sql", sql), null);
        ask(caller, e, record, new Question(Set.of(SqlKind.READ), "読み取りを実行します" + (lowered ? "（書き込めないアカウントとは未確認）" : ""), sql == null ? action : sql, sql,
                parameters == null ? List.of() : List.of(parameters), null), fingerprint);
    }

    /** この会話で、すべての種類が許可済みか。危険な変更と表定義の変更は、いつも確認する。 */
    boolean granted(Caller caller, Entry e, Set<SqlKind> kinds, String fingerprint) {
        return kinds.stream().allMatch(k -> sessionable(k) && sessions.granted(caller.session, e.name(), k, fingerprint));
    }

    private static boolean sessionable(SqlKind k) { return k == SqlKind.READ || k == SqlKind.CHANGE; }

    void requireForm(Caller caller, Map<String, Object> record) throws DbmcpException {
        if (caller.approver.available()) return;
        record.put("decision", "unavailable");
        throw new DbmcpException(ErrorCode.APPROVAL_UNAVAILABLE, "この操作には利用者の確認が要りますが、確認のフォームを出せません");
    }

    /** 人への確認。what は何をするか、line はフォームに出す1行、sql は全文を見せるSQL（なければ null）。 */
    record Question(Set<SqlKind> kinds, String what, String line, String sql, List<List<Object>> parameterSets, String reason) {}

    void ask(Caller caller, Entry e, Map<String, Object> record, Question q, String fingerprint) throws DbmcpException {
        Path full = null;
        form.lock();
        try {
            // 待っている間に、前の答えで許可されたかもしれない。
            if (granted(caller, e, q.kinds, fingerprint)) {
                record.put("decision", "session");
                return;
            }
            StringBuilder message = new StringBuilder(e.name()).append("（").append(e.config().environment().label).append("）で").append(q.what);
            message.append('\n').append(Text.oneLine(q.line, 74));
            if (q.sql != null) {
                full = savePending(e, q);
                message.append("\nSQLの全文: ").append(home.display(full));
            }
            Approver.Answer answer = caller.approver.ask(message.toString(), caller.session != null && q.kinds.stream().allMatch(Service::sessionable));
            switch (answer) {
                case ONCE -> record.put("decision", "once");
                case SESSION -> {
                    record.put("decision", "session");
                    if (caller.session != null) q.kinds.forEach(k -> sessions.grant(caller.session, e.name(), k, fingerprint));
                }
                case DENIED -> {
                    record.put("decision", "declined");
                    throw new DbmcpException(ErrorCode.APPROVAL_DECLINED, "利用者が許可しませんでした");
                }
                case NO_ANSWER -> {
                    record.put("decision", "noAnswer");
                    throw new DbmcpException(ErrorCode.APPROVAL_DECLINED, "利用者の答えがありませんでした");
                }
            }
        } catch (IOException x) {
            throw new DbmcpException(ErrorCode.INTERNAL_ERROR, "承認待ちのSQLを保存できません: " + x.getMessage());
        } finally {
            form.unlock();
            if (full != null) {
                try {
                    Files.deleteIfExists(full);
                } catch (IOException x) {
                    // 次の起動時に片付ける。
                }
            }
        }
        // 答えを待つ間に設定が変わっていたら、承認した内容とは別のものになる。
        if (!Approvals.fingerprint(approvedEntry(e.name())).equals(fingerprint))
            throw new DbmcpException(ErrorCode.CONFIG_CHANGED, "確認の間に、接続先の設定が変わりました。もう一度実行してください", "dbmcp connection approve " + e.name());
    }

    private Path savePending(Entry e, Question q) throws IOException {
        String name = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".sql";
        Path p = home.pending().resolve(name);
        StringBuilder b = new StringBuilder("-- 接続先: ").append(e.name()).append('\n');
        if (q.reason != null) b.append("-- 理由: ").append(q.reason.replaceAll("\\s+", " ")).append('\n');
        for (List<Object> set : q.parameterSets)
            if (!set.isEmpty()) b.append("-- パラメータ: ").append(Frames.JSON.writeValueAsString(set)).append('\n');
        SecureFiles.write(p, b.append(q.sql).append('\n').toString());
        return p;
    }

    /** 準備だけでは実行されないと確かめた相手だけで、事前の検査を使う。 */
    private boolean canPrepare(Entry e) throws DbmcpException {
        if (!e.driver().profile().equals("generic")) return true;
        Approvals.WriteTest t = approvals.writeTest(key(), e);
        return t != null && t.prepareSafe();
    }

    private String accountStateChecked(Entry e) throws DbmcpException {
        if (e.driver().profile().equals("generic")) {
            Approvals.WriteTest t = approvals.writeTest(key(), e);
            return t != null && t.readRefused() ? "verified" : "unverified";
        }
        return state(e, verify(e, false));
    }

    /** 権限の一覧では分からない相手だけ、--write-test の結果を使う。 */
    private String state(Entry e, Map<String, Object> check) throws DbmcpException {
        Object readOnly = check.get("accountReadOnly");
        if (readOnly != null) return Boolean.TRUE.equals(readOnly) ? "verified" : "unverified";
        Approvals.WriteTest t = approvals.writeTest(key(), e);
        return t != null && t.readRefused() ? "verified" : "unverified";
    }

    /** 一覧に出す状態。DBにはつながない。 */
    private String accountState(Entry e) {
        try {
            if (e.driver() != null && e.driver().profile().equals("generic")) return accountStateChecked(e);
            Verified v;
            synchronized (verified) { v = verified.get(e.name()); }
            if (v == null || e.driver() == null || !v.fingerprint.equals(Approvals.fingerprint(e))) return "notChecked";
            return state(e, v.check);
        } catch (DbmcpException x) {
            return "notChecked";
        }
    }

    private Map<String, Object> verify(Entry e, boolean again) throws DbmcpException {
        String fingerprint = Approvals.fingerprint(e);
        synchronized (verified) {
            Verified v = verified.get(e.name());
            if (!again && v != null && v.fingerprint.equals(fingerprint) && clock.instant().isBefore(v.at.plus(RECHECK))) return v.check;
        }
        Map<String, Object> check = read(e, Map.of("type", "check"), null);
        synchronized (verified) { verified.put(e.name(), new Verified(fingerprint, check, clock.instant())); }
        return check;
    }

    /** 書き込み用アカウントで、何を取り消せるか。 */
    Map<String, Object> writeCheck(Entry e) throws DbmcpException {
        String fingerprint = Approvals.fingerprint(e);
        synchronized (writeChecks) {
            Verified v = writeChecks.get(e.name());
            if (v != null && v.fingerprint.equals(fingerprint) && clock.instant().isBefore(v.at.plus(RECHECK))) return v.check;
        }
        Map<String, Object> check = call(e, Use.WRITE, w -> w.call(Map.of("type", "checkWrite"), Duration.ofSeconds(e.config().limits().timeoutSeconds()), null));
        synchronized (writeChecks) { writeChecks.put(e.name(), new Verified(fingerprint, check, clock.instant())); }
        return check;
    }

    void forgetWriteCheck(Entry e) {
        synchronized (writeChecks) { writeChecks.remove(e.name()); }
    }

    // ---- 記録と整形 ----

    /** 変更の前に書く記録。書けなければ、変更しない。 */
    void recordBefore(Map<String, Object> record) throws DbmcpException {
        Map<String, Object> m = new LinkedHashMap<>(record);
        m.put("phase", "before");
        try {
            log.write(m);
        } catch (IOException | RuntimeException x) {
            throw new DbmcpException(ErrorCode.INTERNAL_ERROR, "記録を書けないので、変更を実行していません: " + x.getMessage());
        }
    }

    private interface Action { Map<String, Object> run(Map<String, Object> record) throws DbmcpException; }

    private Map<String, Object> logged(Caller caller, String connection, String sql, Action action) throws DbmcpException {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("time", OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS).toString());
        record.put("callId", java.util.UUID.randomUUID().toString());
        record.put("claudeSessionId", caller.session);
        record.put("tool", caller.tool);
        record.put("connection", connection);
        if (sql != null) record.put("sql", sql);
        long start = System.nanoTime();
        Map<String, Object> result = null;
        DbmcpException failure = null;
        try {
            result = action.run(record);
        } catch (DbmcpException x) {
            failure = x;
            record.put("error", x.code.name());
            if (x.sqlState != null) record.put("sqlState", x.sqlState);
        } catch (RuntimeException x) {
            // 予想外の異常でも、中身をAIに見せずに終える。
            System.err.println("dbmcp: " + x);
            for (StackTraceElement s : x.getStackTrace()) System.err.println("    at " + s);
            failure = new DbmcpException(ErrorCode.INTERNAL_ERROR, x.getClass().getSimpleName());
            record.put("error", failure.code.name());
        }
        record.put("elapsedMs", (System.nanoTime() - start) / 1_000_000);
        try {
            log.write(record);
        } catch (IOException | RuntimeException x) {
            System.err.println("dbmcp: 記録を書けません: " + x);
            if (result != null) addWarning(result, "dbmcpの記録を書けませんでした。利用者に伝えてください");
        }
        if (failure != null) throw failure;
        return result;
    }

    private static void addWarning(Map<String, Object> m, String text) {
        List<Object> w = new ArrayList<>();
        w.add(text);
        if (m.get("warnings") instanceof List<?> old) w.addAll(old);
        m.put("warnings", w);
    }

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

    @Override public void close() { pool.close(); }
}
