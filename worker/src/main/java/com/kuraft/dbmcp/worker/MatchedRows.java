package com.kuraft.dbmcp.worker;

import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * UPDATEとDELETEで変わる行を、変える前に同じトランザクションの中で読む。下見で見せるためと、変更前の値を残すために使う。
 * 補助なので、読めなくても変更は続ける。
 */
final class MatchedRows {
    private static final int MAX_SAVED_BYTES = 16 * 1024 * 1024;
    private static final int MAX_SAVED_VALUE = 1_000_000;

    private final Session session;
    private final Profile profile;
    private final Connection c;
    /** 本体が作ったSELECTと、もとのパラメータの何番目を使うか。 */
    private final String sql;
    private final List<?> numbers;

    MatchedRows(Session session, Profile profile, Connection c, Map<?, ?> matched) {
        this.session = session;
        this.profile = profile;
        this.c = c;
        // ほかの表と組み合わせたSELECTでは、関係のない表の行までロックしてしまう。
        this.sql = matched.get("sql") + (Boolean.TRUE.equals(matched.get("joined")) ? "" : profile.lockRows());
        this.numbers = (List<?>) matched.get("parameters");
    }

    /** 初めの何行か。読めなければ null。 */
    Map<String, Object> sample(List<?> sets, int rows, int maxBytes, int maxValueChars) throws SQLException, Failure {
        try {
            return read(sets, rows, maxBytes, new Values.Reader(maxValueChars, false));
        } catch (Unreadable e) {
            return null;
        }
    }

    /** すべての行をファイルに書き足す。書けなければ失敗し、変更も行わない。結果は、答えに入れる項目。 */
    Map<String, Object> save(List<?> sets, int maxRows, Path file) throws SQLException, Failure {
        Map<String, Object> rows;
        try {
            rows = read(sets, maxRows, MAX_SAVED_BYTES, new Values.Reader(MAX_SAVED_VALUE, true));
        } catch (Unreadable e) {
            return Map.of("savedRowsProblem", "変更前の行を読めなかったので、残していません: " + e.getMessage());
        }
        List<?> all = (List<?>) rows.get("rows");
        List<String> lines = new ArrayList<>();
        lines.add(Frames.JSON.writeValueAsString(Map.of("columns", rows.get("columns"))));
        for (Object row : all) lines.add(Frames.JSON.writeValueAsString(row));
        try {
            Files.write(file, lines, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new Failure("INTERNAL_ERROR", "変更前の行をファイルに残せないので、変更していません: " + e.getMessage());
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("savedRows", all.size());
        if (rows.get("truncatedBy") != null) r.put("savedRowsProblem", "変更前の行は多いので、初めの " + all.size() + " 行だけを残しました");
        else if (all.stream().anyMatch(row -> ((List<?>) row).stream().anyMatch(Values::isPartial))) r.put("savedRowsProblem", "変更前の行に長すぎる値があり、その値は全体を残していません");
        return r;
    }

    private static final class Unreadable extends Exception {
        Unreadable(String message) { super(message, null, false, false); }
    }

    private Map<String, Object> read(List<?> sets, int maxRows, int maxBytes, Values.Reader reader) throws SQLException, Failure, Unreadable {
        // PostgreSQLでは、失敗するとトランザクションの全体が使えなくなるので、ここまで戻せるようにする。
        Savepoint before = c.getAutoCommit() ? null : c.setSavepoint();
        try (PreparedStatement s = c.prepareStatement(sql)) {
            session.running(s);
            Map<String, Object> all = null;
            int left = maxRows;
            for (Object set : sets) {
                Values.bind(s, numbers.stream().map(n -> ((List<?>) set).get((Integer) n)).toList(), profile.typedByValue());
                Map<String, Object> part;
                try (ResultSet rs = s.executeQuery()) {
                    part = Values.read(rs, left, maxBytes, reader, profile.typedByValue());
                }
                all = Values.merge(all, part);
                left = maxRows - ((List<?>) all.get("rows")).size();
                if (all.get("truncatedBy") != null) break;
            }
            return all;
        } catch (SQLException | IndexOutOfBoundsException e) {
            session.checkCancelled();
            if (before != null) c.rollback(before);
            throw new Unreadable(e instanceof SQLException x ? session.sqlFailure(x).getMessage() : "パラメータの数が ? の数と合いません");
        }
    }
}
