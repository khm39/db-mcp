package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** 読み取り用アカウントで書き込めないか、書き込み用アカウントで何を取り消せるかを調べて、しばらく覚えておく。 */
final class Accounts {
    /** 調べ直すまでの時間。DBの側で権限が変わることがあるため。 */
    private static final Duration RECHECK = Duration.ofMinutes(30);

    private record Checked(String fingerprint, Map<String, Object> result, Instant at) {}

    private final Databases databases;
    private final Clock clock;
    private final Map<String, Checked> checks = new HashMap<>();

    Accounts(Databases databases, Clock clock) {
        this.databases = databases;
        this.clock = clock;
    }

    /** 読み取り用アカウントで書き込めないと、確かめられたか。 */
    boolean readOnly(Caller caller, Entry e) throws DbmcpException {
        return generic(e) ? readRefused(e) : readOnly(e, checkRead(caller, e, false));
    }

    /** 権限の一覧では分からない相手だけ、--write-test の結果を使う。 */
    private boolean readOnly(Entry e, Map<String, Object> check) throws DbmcpException {
        return check.get("accountReadOnly") instanceof Boolean known ? known : readRefused(e);
    }

    private boolean readRefused(Entry e) throws DbmcpException {
        Approvals.WriteTest t = databases.writeTest(e);
        return t != null && t.readRefused();
    }

    /** 一覧に出す状態。DBにはつながない。 */
    String state(Entry e) {
        try {
            if (e.driver() == null) return "notChecked";
            if (generic(e)) return readRefused(e) ? "verified" : "unverified";
            Map<String, Object> check = remembered(e, Use.READ, Duration.ofDays(1));
            return check == null ? "notChecked" : readOnly(e, check) ? "verified" : "unverified";
        } catch (DbmcpException x) {
            return "notChecked";
        }
    }

    private static boolean generic(Entry e) { return e.driver().profile().equals("generic"); }

    /** 製品、版、読み取り用アカウントの権限。again なら、覚えているものを使わない。 */
    Map<String, Object> checkRead(Caller caller, Entry e, boolean again) throws DbmcpException { return check(caller, e, Use.READ, "check", again); }

    /** この種類（data、truncate、schema）の変更を取り消せるか。 */
    boolean reversible(Caller caller, Entry e, String kind) throws DbmcpException {
        Object known = ((Map<?, ?>) check(caller, e, Use.WRITE, "checkWrite", false).get("reversible")).get(kind);
        if (known != null) return Boolean.TRUE.equals(known);
        Approvals.WriteTest t = databases.writeTest(e);
        return t != null && t.rollbackWorks();
    }

    /** 調べた後で、表の作りが変わったと分かったとき。 */
    void forgetReversible(Entry e) {
        synchronized (checks) { checks.remove(key(e, Use.WRITE)); }
    }

    /** 準備だけでは実行されないと確かめた相手だけで、実行前の検査を使う。 */
    boolean canPrepare(Entry e) throws DbmcpException {
        if (!generic(e)) return true;
        Approvals.WriteTest t = databases.writeTest(e);
        return t != null && t.prepareSafe();
    }

    private Map<String, Object> check(Caller caller, Entry e, Use use, String type, boolean again) throws DbmcpException {
        Map<String, Object> old = again ? null : remembered(e, use, RECHECK);
        if (old != null) return old;
        Map<String, Object> result = databases.call(caller, e, use, Map.of("type", type), () -> {});
        synchronized (checks) { checks.put(key(e, use), new Checked(Approvals.fingerprint(e), result, clock.instant())); }
        return result;
    }

    private Map<String, Object> remembered(Entry e, Use use, Duration limit) {
        synchronized (checks) {
            Checked c = checks.get(key(e, use));
            return c != null && c.fingerprint.equals(Approvals.fingerprint(e)) && clock.instant().isBefore(c.at.plus(limit)) ? c.result : null;
        }
    }

    private static String key(Entry e, Use use) { return e.name() + "/" + use.key(); }
}
