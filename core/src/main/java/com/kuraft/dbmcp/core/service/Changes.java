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

/** 変更の下見と実行。件数が、見込み、上限、確認のときの件数に合うときだけ確定する。 */
final class Changes {
    private static final int MAX_SETS = 1000;
    /** 下見で見せる、変わる行の数。 */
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

    /** AIから受け取る変更。parameterSets は、同じSQLを繰り返すときのパラメータの組。 */
    record Request(String sql, List<List<Object>> parameterSets, String reason, Long expectedRows) {}

    /** 権限を決めた後の変更。kinds は、権限を見る種類。 */
    private record Plan(Caller caller, Entry e, Request request, Statement statement, ChangeTargets targets, Set<SqlKind> kinds, boolean reversible, Map<String, Object> record) {
        /** 変わる行数を、DBが返すもの。 */
        boolean counted() { return kind(statement).equals("data"); }

        /** 表の中身をまとめて消しうるもの。変わる行数は、DBが返さないので先に数える。 */
        boolean empties() { return statement.truncate() || statement.drop(); }

        /** 実行しないと分からないことを、先に調べられるか。取り消せなくても、消える行数だけは数えられる。 */
        boolean canTry() { return reversible || empties(); }

        int maxChanged() { return e.config().limits().maxChangedRows(); }
    }

    private static String kind(Statement s) { return s.kinds().contains(SqlKind.SCHEMA) ? "schema" : s.truncate() ? "truncate" : "data"; }

    Map<String, Object> preview(Caller caller, String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        Plan p = plan(caller, connectionId, q, record);
        // 元に戻すので、Askでも確認しない。Denyは、下見も断る。
        record.put("decision", permission(p) == Permission.ALLOW ? "allow" : "preview");
        if (!p.reversible) throw new DbmcpException(ErrorCode.PREVIEW_UNAVAILABLE, "この接続先のこの変更は、取り消せると確かめられません");
        // 行の中身を見せるのは、確認なしで読んでよい接続先だけ。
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
            m.put("notice", "sampleRowsは、" + Results.NOTICE.replaceFirst("^rowsは", ""));
        }
        String note = "実行してから取り消しました。データは変わっていません";
        if (reply.affected() > p.maxChanged()) note = "上限（" + p.maxChanged() + "行）を超えるので、このままでは実行できません";
        else if (p.counted()) note += reply.sample() != null
                ? "。sampleRows は、変わる行の一部の、変更前の値です。変えたい行だけが含まれ、行数も意図どおりなら、その行数を expectedRowCount に入れて execute_sql_change を呼びます"
                : "。変わる行の中身は、同じ条件のSELECTを execute_sql_query で実行して確かめてください。意図どおりなら、その行数を expectedRowCount に入れて execute_sql_change を呼びます";
        m.put("note", note);
        return m;
    }

    Map<String, Object> execute(Caller caller, String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        Plan p = plan(caller, connectionId, q, record);
        if (p.counted() && q.expectedRows == null)
            throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "expectedRowCount が要ります。変わるはずの行数を入れてください。分からなければ、preview_sql_change で確かめられます");
        if (!p.reversible && q.parameterSets.size() > 1)
            throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "取り消せない変更なので、queryParameterSets は使えません。途中で失敗すると一部だけが残ります。queryParameters で1組ずつ実行してください");
        mismatches.check(connectionId, q);

        Map<String, Object> request = request(p);
        if (permission(p) == Permission.ALLOW) record.put("decision", "allow");
        else {
            ChangeReply approved = ask(p);
            // 人が見た件数と変わっていたら、確定しない。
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
            m.put("note", "取り消せない変更なので、" + (p.counted() ? "件数を確かめずに" : "取り消せない形で") + "確定しました"
                    + (p.counted() && !q.expectedRows.equals(reply.affected()) ? "。見込みの " + q.expectedRows + " 行と違います。利用者に伝えてください" : ""));
        }
        reply.addRows(m);
        return m;
    }

    // ---- 判定 ----

    private Plan plan(Caller caller, String connectionId, Request q, Map<String, Object> record) throws DbmcpException {
        if (q.sql.length() > Service.MAX_SQL) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "SQLが長すぎます（" + Service.MAX_SQL + "文字まで）");
        if (q.parameterSets.size() > MAX_SETS) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "queryParameterSets は " + MAX_SETS + " 組までです");
        Entry e = databases.entry(connectionId);
        Dialect dialect = Dialect.ofProfile(e.driver().profile());
        Statement st = SqlClassifier.read(q.sql, dialect);
        record.put("kinds", st.kinds().stream().map(k -> k.key).toList());
        databases.checkApproved(e);
        if (st.kinds().equals(Set.of(SqlKind.READ))) throw new DbmcpException(ErrorCode.NOT_A_CHANGE, "読み取りのSQLです");
        if (kind(st).equals("data") && !st.single())
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "1つの文の中に変更が2つ以上あるか、WITH の中に変更があるため、変わる行数を確かめられません。変更を1つずつの文に分けてください");
        // 書けない種類なら、つなぐ前に断る。取り消せるかどうかで厳しくなる分は、後で足す。
        Set<SqlKind> kinds = EnumSet.copyOf(st.kinds());
        if (st.returning()) kinds.add(SqlKind.READ);
        Guard.refuseDenied(e, kinds, record);
        if (e.config().write() == null)
            throw new DbmcpException(ErrorCode.WRITE_ACCOUNT_MISSING, "接続先 " + e.name() + " には、書き込み用の設定がありません", "db-mcp connection write " + e.name());
        boolean reversible = accounts.reversible(caller, e, kind(st));
        if (!reversible && kinds.remove(SqlKind.CHANGE)) kinds.add(SqlKind.RISKY_CHANGE);
        Guard.refuseDenied(e, kinds, record);
        record.put("reversible", reversible);
        return new Plan(caller, e, q, st, ChangeTargets.read(q.sql, dialect), kinds, reversible, record);
    }

    private static Permission permission(Plan p) {
        return p.kinds.stream().anyMatch(k -> Guard.permission(p.e, k) == Permission.ASK) ? Permission.ASK : Permission.ALLOW;
    }

    // ---- 確認 ----

    /** 先に試して件数を調べてから、人に確認する。フォームに出した件数を返す。確認しなかったか、試せなければ null。 */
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
            // 間違ったSQLや、件数の違う変更のために人を呼ばない。
            Map<String, Object> request = request(p);
            addLimits(p, request);
            request.put("unknownIsApproved", true);
            tried = run(p, request);
        }
        String action = p.statement.kinds().contains(SqlKind.SCHEMA) ? "表の定義を変えます" : p.statement.truncate() ? "表の中身をすべて消します" : "データを変えます";
        if (tried != null && !tried.count().isEmpty()) action += "。" + tried.count();
        if (!p.reversible) action += "。取り消せません" + (tried == null && !p.kinds.contains(SqlKind.SCHEMA) ? "。件数は不明です" : "");
        guard.ask(p.caller, p.e, new Guard.Question(wanted, action, null, p.request.sql, p.request.parameterSets, p.request.reason,
                tried == null ? List.of() : tried.warnings()), fingerprint, p.record);
        return tried;
    }

    // ---- 実行 ----

    /** ドライバ用プロセスへの依頼。このままでは確定しない。 */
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
        p.record.remove("committed"); // 確認の前に試したときのもの。ここからは、結果が分かるまで書かない
        Path values = journal.beforeChange(p.e, p.record, p.request.parameterSets);
        if (values != null) request.put("valuesFile", values.toString());
        boolean keep = false;
        try {
            ChangeReply reply = run(p, request);
            keep = true;
            reply.recordSavedRows(p.record);
            return reply;
        } catch (DbmcpException x) {
            // 変わったかもしれないときは残す。
            keep = x.code == ErrorCode.OUTCOME_UNKNOWN || !p.reversible;
            throw x;
        } finally {
            if (keep && values != null) p.record.put("valuesFile", databases.store.home().root().relativize(values).toString().replace('\\', '/'));
            else journal.discard(values);
        }
    }

    /** 実行し、見込みや上限に合わずに取り消されていれば、エラーにする。 */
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
                yield new DbmcpException(ErrorCode.ROW_COUNT_MISMATCH, "見込みは " + p.request.expectedRows + " 行でしたが、実際は " + reply.count() + "でした");
            }
            case "approved" -> new DbmcpException(ErrorCode.APPROVED_COUNT_CHANGED, "利用者が確認した後で件数が変わりました。今の件数: " + reply.count());
            case "limit" -> new DbmcpException(ErrorCode.TOO_MANY_ROWS, "変わる行が " + reply.count() + "で、上限の " + p.maxChanged() + " 行を超えます");
            case "unknown" -> new DbmcpException(ErrorCode.ROW_COUNT_UNKNOWN, "消える行数を数えられません。書き込み用アカウントで表を読めないか、表の名前が分からない書き方です");
            default -> throw new IllegalStateException("知らない理由です: " + reply.stopped());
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
            if (x.code == ErrorCode.PREVIEW_UNAVAILABLE) accounts.forgetReversible(p.e); // 調べた後で、表の作りが変わった
            if (commit && !sent[0]) p.record.put("committed", false);
            if (!commit || !sent[0] || x.code == ErrorCode.OUTCOME_UNKNOWN) throw x;
            if (died[0]) throw new DbmcpException(ErrorCode.OUTCOME_UNKNOWN, "答えが届く前に、ドライバ用プロセスが終わりました（" + x.getMessage() + "）");
            if (p.reversible) p.record.put("committed", false);
            String now = p.reversible ? "。変更は確定していません" : "。取り消せない変更なので、途中まで変わっている可能性があります";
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
