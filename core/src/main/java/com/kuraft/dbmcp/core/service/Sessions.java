package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.sql.SqlKind;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** The conversations in Claude Code and "Allow for this session". Kept only in memory. */
public final class Sessions {
    static final Duration PERMIT = Duration.ofHours(8);
    private static final Duration NOTICE = Duration.ofMinutes(5);

    private record Permit(String session, String connection, SqlKind kind) {}
    private record Granted(Instant until, String fingerprint) {}
    private record Notice(String session, Instant at) {}

    private final Clock clock;
    private final Map<String, Notice> calls = new HashMap<>();
    private final Map<Permit, Granted> permits = new HashMap<>();

    public Sessions(Clock clock) { this.clock = clock; }

    /** A hook reported a coming call and the ID of its conversation. */
    public synchronized void calling(String session, String toolUseId) {
        Instant old = clock.instant().minus(NOTICE);
        calls.values().removeIf(n -> n.at.isBefore(old));
        calls.put(toolUseId, new Notice(session, clock.instant()));
    }

    /** The conversation ended. Discards everything that was allowed in it. */
    public synchronized void ended(String session) {
        calls.values().removeIf(n -> n.session.equals(session));
        permits.keySet().removeIf(p -> p.session.equals(session));
    }

    /** Finds the ID of the conversation from the ID of the call. Null if no hook reported it. Works only once. */
    public synchronized String sessionOf(String toolUseId) {
        Notice n = toolUseId == null ? null : calls.remove(toolUseId);
        return n == null || n.at.isBefore(clock.instant().minus(NOTICE)) ? null : n.session;
    }

    synchronized void grant(String session, String connection, SqlKind kind, String fingerprint) {
        permits.put(new Permit(session, connection, kind), new Granted(clock.instant().plus(PERMIT), fingerprint));
    }

    synchronized boolean granted(String session, String connection, SqlKind kind, String fingerprint) {
        if (session == null) return false;
        Permit p = new Permit(session, connection, kind);
        Granted g = permits.get(p);
        if (g == null) return false;
        if (g.fingerprint.equals(fingerprint) && clock.instant().isBefore(g.until)) return true;
        permits.remove(p);
        return false;
    }
}
