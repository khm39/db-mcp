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
 * 変更を1文だけ実行し、件数を確かめてから確定する。見込みや上限に合わなければ取り消す。
 * 取り消せない変更（reversible が false）は、先に数えられる件数だけを確かめて、そのまま実行する。
 */
final class Change {
    /** データの変更をどこまで取り消せるか。null は、製品からは分からないこと。 */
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
    /** data、truncate、schema のどれか。DBが件数を返すのは data だけ。 */
    private final String kind;
    /** 同じSQLを繰り返すときのパラメータの組。1つもなければ、空の1組。 */
    private final List<?> sets;

    private long changed;
    private Long others;
    private Emptied emptied;
    private final List<String> warnings = new ArrayList<>();
    private Map<String, Object> returned;
    private Map<String, Object> keys;
    private String keysProblem;
    /** 変わる行を先に読んで分かったこと。そのまま答えに入れる。 */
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
            // 何が消えるかはDBに聞く。一度実行して、消えた表の印を取り、元に戻してから数える。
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
            // 自動で付いた番号を取るには、表を読む権限も要る製品がある。番号をあきらめて、初めからやり直す。
            if (!flag("generatedKeys") || !"42501".equals(e.getSQLState())) throw e;
            restart();
            before = touched();
            keysProblem = "書き込み用アカウントでこの表を読めないので、自動で付いた番号を取れませんでした";
            execute(false);
        }
        if (trial != null && !trial.equals(profile.emptiedMark(c, kind)))
            throw new Failure("SQL_ERROR", "消える表が、数えている間に変わったので、取り消しました。もう一度実行してください");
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

    /** 確定してはいけない理由。なければ null。取り消せない変更では、実行の前に分かることだけを調べる。 */
    private String reasonToStop() {
        Long expected = limit("expectedRows"), max = limit("maxChangedRows");
        Long approvedOthers = limit("approvedOtherRows"), approvedEmptied = limit("approvedEmptiedRows");
        if (reversible && kind.equals("data") && expected != null && expected != changed) return "expected";
        if (emptied != null && emptied.rows() == null) {
            if (approvedEmptied != null) return "approved"; // 人が見た行数があるのに、数えられなくなった
            return commit && !flag("unknownIsApproved") ? "unknown" : null;
        }
        // CREATE TABLE AS でも件数を返すDBがあるが、もとからある行が変わるわけではない。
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

    // ---- 実行の前と後 ----

    private void begin() throws SQLException, Failure {
        c.setAutoCommit(!reversible);
        profile.beginWrite(c);
        // 許可を決めた後で表の作りが変わっていれば、取り消せるつもりで実行してしまう。
        if (reversible && Boolean.FALSE.equals(profile.reversible(c).of(kind)))
            throw new Failure("PREVIEW_UNAVAILABLE", "この変更は、取り消せると確かめられません");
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
        // 上限を超える分は、どうせ確定しないので読まない。
        if (request.get("valuesFile") instanceof String file) matched.putAll(rows.save(sets, (Integer) request.get("maxChangedRows"), Path.of(file)));
    }

    private void commit() throws SQLException, Failure {
        session.beforeCommit();
        try {
            c.commit();
        } catch (SQLException e) {
            // 接続が生きていれば、DBが確定を断ったと分かる。切れていれば、確定の前か後かは分からない。
            boolean alive;
            try {
                alive = c.isValid(2);
            } catch (SQLException | RuntimeException | AbstractMethodError x) {
                alive = false;
            }
            if (alive) throw e;
            Failure f = session.sqlFailure(e);
            throw new Failure("OUTCOME_UNKNOWN", "確定の途中で接続が切れました: " + f.getMessage(), f.sqlState, f.vendorCode);
        }
    }

    // ---- 1文の実行 ----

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
                    throw new Failure(f.code, "パラメータの" + (i + 1) + "組目で失敗しました。" + f.getMessage(), f.sqlState, f.vendorCode);
                } catch (Failure e) {
                    throw sets.size() == 1 ? e : new Failure(e.code, "パラメータの" + (i + 1) + "組目: " + e.getMessage(), e.sqlState, e.vendorCode);
                }
            }
        }
    }

    private void one(PreparedStatement s, List<?> parameters, boolean wantsKeys) throws SQLException, Failure {
        Values.bind(s, parameters, profile.typedByValue());
        long n;
        if (s.execute()) {
            // RETURNING の行。DBが変えた行と、同じ数だけ返る。
            if (!flag("returning") && reversible) throw new Failure("SQL_ERROR", "行を返すSQLとは判定していなかったので、取り消しました");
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
            n++; // 打ち切りを決めた行も、もう読んでいる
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
            // 番号が取れないだけで、変更は済んでいる。ただし、トランザクションが壊れた製品では、この後の確定が失敗する。
            part = null;
        }
        if (part == null) keysProblem = "このドライバからは、自動で付いた番号を取れませんでした";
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
