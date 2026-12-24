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

/** Checks whether the read account is unable to write, and what the write account can roll back. Remembers the results for a while. */
final class Accounts {
    /** The time until the next check, because permissions can change in the database. */
    private static final Duration RECHECK = Duration.ofMinutes(30);

    private record Checked(String fingerprint, Map<String, Object> result, Instant at) {}

    private final Databases databases;
    private final Clock clock;
    private final Map<String, Checked> checks = new HashMap<>();

    Accounts(Databases databases, Clock clock) {
        this.databases = databases;
        this.clock = clock;
    }

    /** Whether it was verified that the read account cannot write. */
    boolean readOnly(Caller caller, Entry e) throws DbmcpException {
        return generic(e) ? readRefused(e) : readOnly(e, checkRead(caller, e, false));
    }

    /** Uses the result of --write-test only where the list of permissions does not tell. */
    private boolean readOnly(Entry e, Map<String, Object> check) throws DbmcpException {
        return check.get("accountReadOnly") instanceof Boolean known ? known : readRefused(e);
    }

    private boolean readRefused(Entry e) throws DbmcpException {
        Approvals.WriteTest t = databases.writeTest(e);
        return t != null && t.readRefused();
    }

    /** The state to show in lists. Does not connect to the database. */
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

    /** The product, its version and the permissions of the read account. With again, does not use remembered results. */
    Map<String, Object> checkRead(Caller caller, Entry e, boolean again) throws DbmcpException { return check(caller, e, Use.READ, "check", again); }

    /** Whether this kind of change (data, truncate, schema) can be rolled back. */
    boolean reversible(Caller caller, Entry e, String kind) throws DbmcpException {
        Object known = ((Map<?, ?>) check(caller, e, Use.WRITE, "checkWrite", false).get("reversible")).get(kind);
        if (known != null) return Boolean.TRUE.equals(known);
        Approvals.WriteTest t = databases.writeTest(e);
        return t != null && t.rollbackWorks();
    }

    /** For when a table's definition turns out to have changed after the check. */
    void forgetReversible(Entry e) {
        synchronized (checks) { checks.remove(key(e, Use.WRITE)); }
    }

    /** Uses the check before running only where it was verified that preparing the SQL does not run it. */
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
