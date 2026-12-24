package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.Settings;
import com.kuraft.dbmcp.core.log.ActivityLog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** すべての呼び出しを記録する。 */
final class Journal {
    interface Action { Map<String, Object> run(Map<String, Object> record) throws DbmcpException; }

    private final ActivityLog log;

    Journal(ActivityLog log) { this.log = log; }

    void purge(Settings settings) { log.purge(settings.logKeepDays(), settings.changeKeepDays()); }

    /** action を実行し、成功しても失敗しても1行を残す。action は、分かったことを record に足す。 */
    Map<String, Object> logged(Caller caller, String connection, String sql, Action action) throws DbmcpException {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("time", OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS).toString());
        record.put("callId", UUID.randomUUID().toString());
        record.put("claudeSessionId", caller.session());
        record.put("tool", caller.tool());
        record.put("connection", connection);
        if (sql != null) record.put("sql", sql);
        long start = System.nanoTime();
        Map<String, Object> result = null;
        DbmcpException failure = null;
        try {
            result = action.run(record);
        } catch (DbmcpException x) {
            failure = x;
            if (x.sqlState != null) record.put("sqlState", x.sqlState);
        } catch (RuntimeException x) {
            // 予想外の異常でも、中身をAIに見せずに終える。
            System.err.println("db-mcp: " + x);
            for (StackTraceElement s : x.getStackTrace()) System.err.println("    at " + s);
            failure = new DbmcpException(ErrorCode.INTERNAL_ERROR, x.getClass().getSimpleName());
        }
        if (failure != null) record.put("error", failure.code.name());
        // 成功していれば、止めるのが間に合わなかったことを表す。
        if (caller.cancellation().requested()) record.put("cancelRequested", true);
        record.put("elapsedMs", (System.nanoTime() - start) / 1_000_000);
        try {
            log.write(record);
        } catch (IOException | RuntimeException x) {
            System.err.println("db-mcp: 記録を書けません: " + x);
            if (result != null) addWarning(result, "DB MCPの記録を書けませんでした。利用者に伝えてください");
        }
        if (failure != null) throw failure;
        return result;
    }

    private static void addWarning(Map<String, Object> m, String text) {
        List<Object> w = new ArrayList<>(List.of(text));
        if (m.get("warnings") instanceof List<?> old) w.addAll(old);
        m.put("warnings", w);
    }

    /**
     * 変更の前に書く記録。終わった後では、記録がないことに気づいても遅いので、書けなければ変更しない。
     * パラメータと変更前の行を残すファイルを返す。残さない設定なら null。
     */
    Path beforeChange(Entry e, Map<String, Object> record, List<List<Object>> parameterSets) throws DbmcpException {
        try {
            Path values = null;
            if (e.config().keepChanges()) {
                Map<String, Object> first = new LinkedHashMap<>();
                for (String key : List.of("time", "callId", "connection", "sql")) first.put(key, record.get(key));
                first.put("parameterSets", parameterSets);
                values = log.createChange((String) record.get("callId"), first);
            }
            Map<String, Object> before = new LinkedHashMap<>(record);
            before.put("phase", "before");
            log.write(before);
            return values;
        } catch (IOException | RuntimeException x) {
            throw new DbmcpException(ErrorCode.INTERNAL_ERROR, "記録を書けないので、変更を実行していません: " + x.getMessage());
        }
    }

    /** 変更しなかったので、パラメータと変更前の行を捨てる。 */
    void discard(Path values) {
        if (values == null) return;
        try {
            Files.deleteIfExists(values);
        } catch (IOException x) {
            // 保存日数を過ぎたら消える。
        }
    }
}
