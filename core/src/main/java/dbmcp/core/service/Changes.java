package dbmcp.core.service;

import dbmcp.core.DbmcpException;
import dbmcp.core.ErrorCode;
import dbmcp.core.config.Approvals;
import dbmcp.core.config.ConfigStore.Entry;
import dbmcp.core.config.ConnectionConfig.Use;
import dbmcp.core.config.Limits;
import dbmcp.core.config.Permission;
import dbmcp.core.service.Service.Caller;
import dbmcp.core.sql.Dialect;
import dbmcp.core.sql.SqlClassifier;
import dbmcp.core.sql.SqlClassifier.Statement;
import dbmcp.core.sql.SqlKind;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 変更の下見と実行。件数が見込みと上限に合うときだけ確定する。 */
final class Changes {
    static final int MAX_SETS = 1000;

    private final Service s;

    Changes(Service s) { this.s = s; }

    /** AIから受け取る変更。parameterSets は、同じSQLを繰り返すときのパラメータの組。 */
    record Request(String sql, List<List<Object>> parameterSets, String reason, Integer expectedRows) {}

    /** 権限を決めた後の変更。kinds は、権限を見る種類。 */
    private record Plan(Entry e, Request request, Statement statement, Set<SqlKind> kinds, boolean reversible) {
        String kind() { return statement.kinds().contains(SqlKind.SCHEMA) ? "schema" : statement.truncate() ? "truncate" : "data"; }
        boolean counted() { return kind().equals("data"); }
    }

    Map<String, Object> preview(Caller caller, String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        Plan p = plan(connectionId, q, record);
        // 元に戻すので、Askでも確認しない。Denyは、下見も断る。
        record.put("decision", permission(p) == Permission.ALLOW ? "allow" : "preview");
        if (!p.reversible) throw new DbmcpException(ErrorCode.PREVIEW_UNAVAILABLE, "この接続先のこの変更は、取り消せると確かめられません");
        Map<String, Object> reply = run(p, false, null, null, record);
        Map<String, Object> m = head(p, reply);
        m.put("committed", false);
        long all = total(reply);
        int max = p.e.config().limits().maxChangedRows();
        if (p.counted() && all > max) m.put("note", "上限（" + max + "行）を超えるので、このままでは実行できません");
        else m.put("note", "実行してから取り消しました。データは変わっていません" + (p.counted() ? "。件数が正しければ、expectedRowCount に changedRowCount の値を入れて execute_sql_change を呼びます" : ""));
        return m;
    }

    Map<String, Object> execute(Caller caller, String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        Plan p = plan(connectionId, q, record);
        if (p.counted() && q.expectedRows == null)
            throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "expectedRowCount が要ります。変わるはずの行数を入れてください。分からなければ、preview_sql_change で確かめられます");
        if (!p.reversible && q.parameterSets.size() > 1)
            throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "取り消せない変更なので、queryParameterSets は使えません。途中で失敗すると一部だけが残ります。queryParameters で1組ずつ実行してください");
        Permission permission = permission(p);
        Long expected = q.expectedRows == null ? null : q.expectedRows.longValue();
        if (permission == Permission.ALLOW) record.put("decision", "allow");
        else ask(caller, p, record);
        Map<String, Object> reply = run(p, true, expected, p.e.config().limits().maxChangedRows(), record);
        checkCounts(p, reply, expected);
        Map<String, Object> m = head(p, reply);
        m.put("committed", true);
        if (!p.reversible) {
            m.put("note", "取り消せない変更なので、件数を確かめずに確定しました"
                    + (p.counted() && !Long.valueOf(total(reply)).equals(expected) ? "。見込みの " + expected + " 行と違います。利用者に伝えてください" : ""));
        }
        if (reply.get("returned") instanceof Map<?, ?> r) {
            m.put("columns", r.get("columns"));
            m.put("rows", r.get("rows"));
            if (r.get("truncatedBy") != null) m.put("rowsOmitted", "RETURNING の行は多いので、一部だけを返しました");
            m.put("notice", Results.NOTICE);
        }
        if (reply.get("generatedKeys") instanceof Map<?, ?> k && !((List<?>) k.get("columns")).isEmpty())
            m.put("generatedKeys", Map.of("columns", ((List<?>) k.get("columns")).stream().map(c -> ((Map<?, ?>) c).get("name")).toList(), "rows", k.get("rows")));
        if (reply.get("generatedKeysProblem") != null) m.put("generatedKeysUnavailable", reply.get("generatedKeysProblem"));
        return m;
    }

    // ---- 判定 ----

    private Plan plan(String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        if (q.sql.length() > Service.MAX_SQL) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "SQLが長すぎます（" + Service.MAX_SQL + "文字まで）");
        if (q.parameterSets.size() > MAX_SETS) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "queryParameterSets は " + MAX_SETS + " 組までです");
        Entry e = s.entry(connectionId);
        Statement st = SqlClassifier.read(q.sql, Dialect.ofProfile(e.driver().profile()));
        record.put("kinds", st.kinds().stream().map(k -> k.key).toList());
        s.checkApproved(e);
        if (st.kinds().equals(Set.of(SqlKind.READ))) throw new DbmcpException(ErrorCode.NOT_A_CHANGE, "読み取りのSQLです");
        boolean data = !st.kinds().contains(SqlKind.SCHEMA) && !st.truncate();
        if (data && !st.single())
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "1つの文の中に変更が2つ以上あるか、WITH の中に変更があるため、変わる行数を確かめられません。変更を1つずつの文に分けてください");
        // 書けない種類なら、つなぐ前に断る。取り消せるかどうかで厳しくなる分は、後で足す。
        Set<SqlKind> kinds = EnumSet.copyOf(st.kinds());
        if (st.returning()) kinds.add(SqlKind.READ);
        refuseDenied(e, kinds, record);
        if (e.config().write() == null)
            throw new DbmcpException(ErrorCode.WRITE_ACCOUNT_MISSING, "接続先 " + e.name() + " には、書き込み用の設定がありません", "dbmcp connection write " + e.name());
        boolean reversible = reversible(e, data ? "data" : st.truncate() ? "truncate" : "schema");
        if (!reversible && kinds.remove(SqlKind.CHANGE)) kinds.add(SqlKind.RISKY_CHANGE);
        refuseDenied(e, kinds, record);
        record.put("reversible", reversible);
        return new Plan(e, q, st, kinds, reversible);
    }

    private static void refuseDenied(Entry e, Set<SqlKind> kinds, Map<String, Object> record) throws DbmcpException {
        for (SqlKind k : kinds)
            if (e.config().permissions().get(k) == Permission.DENY) {
                record.put("decision", "deny");
                throw Service.denied(e, k);
            }
    }

    private static Permission permission(Plan p) {
        return p.kinds.stream().anyMatch(k -> p.e.config().permissions().get(k) == Permission.ASK) ? Permission.ASK : Permission.ALLOW;
    }

    private boolean reversible(Entry e, String kind) throws DbmcpException {
        Object answer = ((Map<?, ?>) s.writeCheck(e).get("reversible")).get(kind);
        if (answer != null) return Boolean.TRUE.equals(answer);
        Approvals.WriteTest t = s.writeTest(e);
        return t != null && t.rollbackWorks();
    }

    private void checkCounts(Plan p, Map<String, Object> reply, Long expected) throws DbmcpException {
        if (reply.get("stopped") == null) return;
        long changed = ((Number) reply.get("changedRows")).longValue();
        if ("expected".equals(reply.get("stopped")))
            throw new DbmcpException(ErrorCode.ROW_COUNT_MISMATCH, "見込みは " + expected + " 行でしたが、実際には " + changed + " 行が変わりました" + others(reply));
        throw new DbmcpException(ErrorCode.TOO_MANY_ROWS, "変わる行が " + changed + " 行" + others(reply) + "で、上限の " + p.e.config().limits().maxChangedRows() + " 行を超えます");
    }

    private static String others(Map<String, Object> reply) {
        return reply.get("otherRows") instanceof Number n && n.longValue() > 0 ? "（連動してほかに " + n + " 行）" : "";
    }

    private static long total(Map<String, Object> reply) {
        long n = reply.get("changedRows") instanceof Number a ? a.longValue() : 0;
        return n + (reply.get("otherRows") instanceof Number b ? b.longValue() : 0);
    }

    // ---- 確認 ----

    private void ask(Caller caller, Plan p, Map<String, Object> record) throws DbmcpException {
        String fingerprint = Approvals.fingerprint(p.e);
        Set<SqlKind> wanted = EnumSet.noneOf(SqlKind.class);
        for (SqlKind k : p.kinds) if (p.e.config().permissions().get(k) == Permission.ASK) wanted.add(k);
        if (s.granted(caller, p.e, wanted, fingerprint)) {
            record.put("decision", "session");
            return;
        }
        s.requireForm(caller, record);
        String what = p.statement.kinds().contains(SqlKind.SCHEMA) ? "表の定義を変えます" : p.statement.truncate() ? "表の中身をすべて消します" : "データを変えます";
        String count;
        Long seen = null;
        if (p.reversible) {
            // 間違ったSQLや、件数の違う変更のために人を呼ばない。
            Long expected = p.request.expectedRows == null ? null : p.request.expectedRows.longValue();
            Map<String, Object> reply = run(p, false, expected, p.e.config().limits().maxChangedRows(), record);
            checkCounts(p, reply, expected);
            seen = reply.get("changedRows") instanceof Number n ? n.longValue() : null;
            count = seen == null ? "" : "。" + seen + "行" + others(reply);
        } else {
            count = p.kind().equals("schema") ? "。取り消せません" : "。取り消せません。件数は不明です";
        }
        s.ask(caller, p.e, record, new Service.Question(wanted, what + count, p.request.sql, p.request.sql, p.request.parameterSets, p.request.reason), fingerprint);
    }

    // ---- 実行 ----

    private Map<String, Object> run(Plan p, boolean commit, Long expected, Integer maxChanged, Map<String, Object> record) throws DbmcpException {
        Limits limits = p.e.config().limits();
        // 終わった後では、記録がないことに気づいても遅い。
        if (commit) s.recordBefore(record);
        Runs.Run run = s.runs.start(p.e.name(), p.request.sql);
        record.put("queryId", run.id);
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "change");
            m.put("sql", p.request.sql);
            m.put("parameterSets", p.request.parameterSets);
            m.put("kind", p.kind());
            m.put("reversible", p.reversible);
            m.put("commit", commit);
            m.put("expectedRows", expected);
            m.put("maxChangedRows", maxChanged);
            m.put("returning", p.statement.returning());
            m.put("generatedKeys", commit && p.statement.values() && !p.statement.returning());
            m.put("maxRows", limits.maxRows());
            m.put("maxBytes", limits.maxResultChars() / 2);
            m.put("maxValueChars", limits.maxValueChars());
            run.checkStopped();
            Map<String, Object> reply = call(p, m, commit, run);
            run.finished((int) Math.min(Integer.MAX_VALUE, reply.get("changedRows") instanceof Number n ? n.longValue() : 0));
            if (reply.get("changedRows") != null) record.put("changedRows", reply.get("changedRows"));
            if (reply.get("otherRows") != null) record.put("otherRows", reply.get("otherRows"));
            record.put("committed", reply.get("committed"));
            return reply;
        } catch (DbmcpException x) {
            run.failed(x.code);
            throw x;
        } catch (RuntimeException x) {
            run.failed(ErrorCode.INTERNAL_ERROR);
            throw x;
        }
    }

    private Map<String, Object> call(Plan p, Map<String, Object> m, boolean commit, Runs.Run run) throws DbmcpException {
        boolean[] died = {false}, sent = {false};
        try {
            return s.call(p.e, Use.WRITE, w -> {
                try {
                    return w.call(m, Duration.ofSeconds(p.e.config().limits().timeoutSeconds()), r -> {
                        sent[0] = true;
                        run.running(r);
                    });
                } catch (DbmcpException x) {
                    died[0] = !w.isAlive();
                    throw x;
                }
            });
        } catch (DbmcpException x) {
            if (x.code == ErrorCode.PREVIEW_UNAVAILABLE) s.forgetWriteCheck(p.e); // 調べた後で、表の作りが変わった
            if (!commit || !sent[0] || x.code == ErrorCode.OUTCOME_UNKNOWN) throw x;
            if (died[0]) throw new DbmcpException(ErrorCode.OUTCOME_UNKNOWN, "答えが届く前に、ドライバ用プロセスが終わりました（" + x.getMessage() + "）");
            String now = p.reversible ? "。変更は確定していません" : "。取り消せない変更なので、途中まで変わっている可能性があります";
            throw new DbmcpException(x.code, x.getMessage() + now, x.command, x.sqlState, x.vendorCode);
        }
    }

    private static Map<String, Object> head(Plan p, Map<String, Object> reply) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connectionId", p.e.name());
        m.put("environment", p.e.config().environment().key());
        if (reply.get("changedRows") != null) m.put("changedRowCount", reply.get("changedRows"));
        List<Object> warnings = new ArrayList<>();
        if (reply.get("otherRows") instanceof Number n && n.longValue() > 0) {
            m.put("otherChangedRowCount", n);
            warnings.add("トリガーや外部キーの連動などで、ほかに " + n + " 行が変わります");
        }
        if (reply.get("warnings") instanceof List<?> w) warnings.addAll(w);
        if (!warnings.isEmpty()) m.put("warnings", warnings);
        return m;
    }
}
