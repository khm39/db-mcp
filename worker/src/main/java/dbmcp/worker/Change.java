package dbmcp.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 変更を1文だけ実行し、件数を確かめてから確定する。見込みや上限に合わなければ取り消す。
 * 取り消せない変更（reversible が false）は、確かめずにそのまま実行する。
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
    }

    private final Session session;
    private final Profile profile;
    private final Connection c;
    private final Map<String, Object> request;
    private final boolean reversible;
    /** data、truncate、schema のどれか。件数が分かるのは data だけ。 */
    private final String kind;

    private long changed;
    private final List<String> warnings = new ArrayList<>();
    private Map<String, Object> returned;
    private Map<String, Object> keys;
    private String keysProblem;

    Change(Session session, Profile profile, Connection c, Map<String, Object> request) {
        this.session = session;
        this.profile = profile;
        this.c = c;
        this.request = request;
        this.reversible = Boolean.TRUE.equals(request.get("reversible"));
        this.kind = (String) request.get("kind");
    }

    Map<String, Object> run() throws SQLException, Failure {
        begin();
        long before = kind.equals("data") ? profile.touchedRows(c) : -1;
        boolean wantsKeys = Boolean.TRUE.equals(request.get("generatedKeys"));
        try {
            execute(wantsKeys);
        } catch (SQLException e) {
            // 自動で付いた番号を取るには、表を読む権限も要る製品がある。番号をあきらめて、初めからやり直す。
            if (!wantsKeys || !reversible || !"42501".equals(e.getSQLState())) throw e;
            c.rollback();
            begin();
            before = profile.touchedRows(c);
            keysProblem = "書き込み用アカウントでこの表を読めないので、自動で付いた番号を取れませんでした";
            execute(false);
        }
        if (reversible) profile.checkConstraints(c);
        long after = before < 0 ? -1 : profile.touchedRows(c);
        Long others = after < 0 ? null : Math.max(0, after - before - changed);

        String stopped = null;
        boolean commit = Boolean.TRUE.equals(request.get("commit"));
        if (reversible && kind.equals("data")) {
            if (request.get("expectedRows") instanceof Number n && n.longValue() != changed) stopped = "expected";
            else if (request.get("maxChangedRows") instanceof Number n && changed + (others == null ? 0 : others) > n.longValue()) stopped = "limit";
        }
        boolean committed = !reversible;
        if (reversible && commit && stopped == null) {
            commit();
            committed = true;
        } else if (reversible) {
            c.rollback();
            String left = profile.rollbackProblem(c);
            if (left != null) warnings.add(left);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("committed", committed);
        r.put("stopped", stopped);
        r.put("changedRows", kind.equals("data") ? changed : null);
        r.put("otherRows", others);
        r.put("warnings", warnings.stream().distinct().limit(10).map(w -> Values.cut(session.hideSecrets(w), 500)).toList());
        r.put("returned", returned);
        r.put("generatedKeys", keys);
        r.put("generatedKeysProblem", keysProblem);
        return r;
    }

    private void begin() throws SQLException, Failure {
        c.setAutoCommit(!reversible);
        profile.beginWrite(c);
        if (!reversible) return;
        // 許可を決めた後で表の作りが変わっていれば、取り消せるつもりで実行してしまう。
        Reversible now = profile.reversible(c);
        Boolean can = switch (kind) {
            case "data" -> now.data;
            case "truncate" -> now.truncate;
            default -> now.schema;
        };
        if (Boolean.FALSE.equals(can)) throw new Failure("PREVIEW_UNAVAILABLE", "この変更は、取り消せると確かめられません");
    }

    private void execute(boolean wantsKeys) throws SQLException, Failure {
        changed = 0;
        returned = null;
        keys = null;
        warnings.clear();
        String sql = (String) request.get("sql");
        List<?> sets = request.get("parameterSets") instanceof List<?> l && !l.isEmpty() ? l : List.of(List.of());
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
            if (!Boolean.TRUE.equals(request.get("returning")) && reversible)
                throw new Failure("SQL_ERROR", "行を返すSQLとは判定していなかったので、取り消しました");
            try (ResultSet rs = s.getResultSet()) {
                n = read(rs);
            }
        } else {
            n = updateCount(s);
        }
        if (n > 0) changed += n;
        if (warnings.size() < 10) warnings.addAll(profile.warnings(c, s));
        if (wantsKeys && n > 0) keys(s, n);
    }

    private long read(ResultSet rs) throws SQLException {
        int room = (Integer) request.get("maxRows") - (returned == null ? 0 : ((List<?>) returned.get("rows")).size());
        Map<String, Object> part = Values.read(rs, Math.max(0, room), (Integer) request.get("maxBytes"), (Integer) request.get("maxValueChars"), profile.typedByValue());
        long n = ((List<?>) part.get("rows")).size();
        if (part.get("truncatedBy") != null) {
            n++; // 打ち切りを決めた行も、もう読んでいる
            while (rs.next()) n++;
        }
        returned = merge(returned, part);
        return n;
    }

    private void keys(PreparedStatement s, long n) throws SQLException {
        Map<String, Object> part;
        try {
            part = profile.generatedKeys(c, s, n);
        } catch (SQLException e) {
            // 番号が取れないだけで、変更は済んでいる。ただし、トランザクションが壊れた製品では、この後の確定が失敗する。
            part = null;
        }
        if (part == null) keysProblem = "このドライバからは、自動で付いた番号を取れませんでした";
        else keys = merge(keys, part);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> merge(Map<String, Object> all, Map<String, Object> part) {
        if (all == null) return part;
        ((List<Object>) all.get("rows")).addAll((List<Object>) part.get("rows"));
        if (part.get("truncatedBy") != null) all.put("truncatedBy", part.get("truncatedBy"));
        return all;
    }

    static long updateCount(Statement s) throws SQLException {
        try {
            return s.getLargeUpdateCount();
        } catch (UnsupportedOperationException | AbstractMethodError | java.sql.SQLFeatureNotSupportedException e) {
            return s.getUpdateCount();
        }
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
}
