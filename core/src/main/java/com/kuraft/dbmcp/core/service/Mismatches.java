package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.wire.Frames;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 見込みの行数が違って取り消した変更を覚えておく。
 * エラーに出た行数をそのまま入れ直すだけでは、見込みと照合する意味がないので、下見で変わる行を確かめるまで断る。
 */
final class Mismatches {
    private static final int KEEP = 100;

    private final Map<String, Long> expected = new LinkedHashMap<>();

    /** 空白の違いだけなら、同じ変更とみなす。 */
    private static String key(String connection, Changes.Request q) {
        return connection + "\n" + q.sql().strip().replaceAll("\\s+", " ") + "\n" + Frames.JSON.writeValueAsString(q.parameterSets());
    }

    synchronized void stopped(String connection, Changes.Request q) {
        expected.put(key(connection, q), q.expectedRows());
        if (expected.size() > KEEP) expected.remove(expected.keySet().iterator().next());
    }

    synchronized void previewed(String connection, Changes.Request q) { expected.remove(key(connection, q)); }

    /** 同じ見込みのままなら、データの側が直ったのかもしれないので通す。 */
    synchronized void check(String connection, Changes.Request q) throws DbmcpException {
        Long before = expected.get(key(connection, q));
        if (before != null && !before.equals(q.expectedRows()))
            throw new DbmcpException(ErrorCode.PREVIEW_REQUIRED, "同じ変更が、見込みの行数と違って取り消されたばかりです。行数だけを変えて、やり直すことはできません");
    }
}
