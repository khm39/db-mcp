package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.Permission;
import com.kuraft.dbmcp.core.config.SecureFiles;
import com.kuraft.dbmcp.core.service.Approver.Answer;
import com.kuraft.dbmcp.core.sql.SqlKind;
import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

/** Decides whether an operation is allowed, and asks a person if needed. Writes the outcome to decision in the record. */
final class Guard {
    /** The width of one line in the form. The form in Claude Code shows at most 3 lines, so keep it short enough not to wrap. */
    private static final int LINE = 74;

    private final Databases databases;
    private final Accounts accounts;
    private final Sessions sessions;
    private final Home home;
    /** Shows one form at a time. */
    private final ReentrantLock form = new ReentrantLock(true);

    Guard(Databases databases, Accounts accounts, Sessions sessions) {
        this.databases = databases;
        this.accounts = accounts;
        this.sessions = sessions;
        this.home = databases.store.home();
    }

    static Permission permission(Entry e, SqlKind kind) { return e.config().permissions().get(kind); }

    static void refuseDenied(Entry e, Set<SqlKind> kinds, Map<String, Object> record) throws DbmcpException {
        for (SqlKind k : kinds)
            if (permission(e, k) == Permission.DENY) {
                record.put("decision", "deny");
                throw new DbmcpException(ErrorCode.NOT_PERMITTED, "Connection " + e.name() + " does not allow this kind of operation: " + k.label);
            }
    }

    /** Whether reading needs no confirmation. Does not ask anyone. */
    boolean readsFreely(Caller caller, Entry e) {
        return permission(e, SqlKind.READ) == Permission.ALLOW || granted(caller, e, Set.of(SqlKind.READ), Approvals.fingerprint(e));
    }

    /** What to read. If sql is null, it is a fixed read such as table information, and what describes it. */
    record Reading(String what, String sql, List<Object> parameters) {
        static Reading fixed(String what) { return new Reading(what, null, List.of()); }
    }

    void permitRead(Caller caller, Entry e, Reading reading, Map<String, Object> record) throws DbmcpException {
        refuseDenied(e, Set.of(SqlKind.READ), record);
        boolean unverified = permission(e, SqlKind.READ) == Permission.ALLOW && !e.config().read().allowUnverified() && !accounts.readOnly(caller, e);
        if (permission(e, SqlKind.READ) == Permission.ALLOW && !unverified) {
            record.put("decision", "allow");
            return;
        }
        String fingerprint = Approvals.fingerprint(e);
        if (granted(caller, e, Set.of(SqlKind.READ), fingerprint)) {
            record.put("decision", "session");
            return;
        }
        requireForm(caller, record);
        // Do not bother a person with wrong SQL.
        if (reading.sql != null && accounts.canPrepare(e)) databases.read(caller, e, Map.of("type", "prepare", "sql", reading.sql));
        ask(caller, e, new Question(Set.of(SqlKind.READ), "Run a read" + (unverified ? " (the account might be able to write)" : ""), reading.what,
                reading.sql, List.of(reading.parameters), null, List.of()), fingerprint, record);
    }

    /** Whether all kinds are already allowed in this conversation. Risky changes and schema changes are always confirmed. */
    boolean granted(Caller caller, Entry e, Set<SqlKind> kinds, String fingerprint) {
        return kinds.stream().allMatch(k -> sessionable(k) && sessions.granted(caller.session(), e.name(), k, fingerprint));
    }

    private static boolean sessionable(SqlKind k) { return k == SqlKind.READ || k == SqlKind.CHANGE; }

    void requireForm(Caller caller, Map<String, Object> record) throws DbmcpException {
        if (caller.approver().available()) return;
        record.put("decision", "unavailable");
        throw new DbmcpException(ErrorCode.APPROVAL_UNAVAILABLE, "This operation needs the user's confirmation, but this app does not support confirmation forms");
    }

    /**
     * A question to a person. action is what will be done. sql is shown in full. If there is none, it is null and target describes the target.
     * warnings are the messages that the database returned when the change was tried.
     */
    record Question(Set<SqlKind> kinds, String action, String target, String sql, List<List<Object>> parameterSets, String reason, List<String> warnings) {
        String message(Entry e, String file) {
            String head = e.name() + " (" + e.config().environment().label + "): " + action;
            // Do not cut important parts such as the row count to make room for a message.
            String withWarning = warnings.isEmpty() ? head : Text.oneLine(head + ". " + warnings.getFirst(), LINE);
            if (withWarning.startsWith(head)) head = withWarning;
            String message = head + "\n" + Text.oneLine(sql == null ? target : sql, LINE);
            if (file == null) return message;
            return message + "\nFull " + (sql == null ? "list" : "SQL") + (warnings.isEmpty() ? "" : " and " + warnings.size() + (warnings.size() == 1 ? " DB message" : " DB messages")) + ": " + file;
        }

        /** Whether the form cannot show everything. SQL always gets a file, a target only if it is too long for its line. */
        boolean needsFile() { return sql != null || !Text.oneLine(target, LINE).equals(Text.oneLine(target, Integer.MAX_VALUE)); }

        String file(Entry e) {
            StringBuilder b = new StringBuilder("-- Connection: ").append(e.name()).append('\n');
            if (reason != null) b.append("-- Reason: ").append(comment(reason)).append('\n');
            warnings.forEach(w -> b.append("-- Message from the database: ").append(comment(w)).append('\n'));
            for (List<Object> set : parameterSets)
                if (!set.isEmpty()) b.append("-- Parameters: ").append(Frames.JSON.writeValueAsString(set)).append('\n');
            return b.append(sql == null ? "-- " + Text.oneLine(target, Integer.MAX_VALUE) : sql).append('\n').toString();
        }

        private static String comment(String text) { return text.strip().replaceAll("\\s+", " "); }
    }

    void ask(Caller caller, Entry e, Question q, String fingerprint, Map<String, Object> record) throws DbmcpException {
        Path file = null;
        form.lock();
        try {
            caller.cancellation().check();
            // An earlier answer may have allowed this while it was waiting.
            if (granted(caller, e, q.kinds, fingerprint)) {
                record.put("decision", "session");
                return;
            }
            if (q.needsFile()) file = savePending(q.file(e));
            boolean offerSession = caller.session() != null && q.kinds.stream().allMatch(Guard::sessionable);
            Answer answer = answer(caller, q.message(e, file == null ? null : home.display(file)), offerSession);
            record.put("decision", switch (answer) {
                case ONCE -> "once";
                case SESSION -> "session";
                case DENIED, DECLINED -> "declined";
                case NO_ANSWER -> "noAnswer";
            });
            caller.cancellation().check();
            if (answer == Answer.DENIED) throw new DbmcpException(ErrorCode.APPROVAL_DECLINED, "The user did not allow it");
            if (answer == Answer.DECLINED) throw new DbmcpException(ErrorCode.APPROVAL_DECLINED, "Either the user declined, or the app declined without showing the confirmation form");
            if (answer == Answer.NO_ANSWER) throw new DbmcpException(ErrorCode.APPROVAL_DECLINED, "The user did not answer");
            if (answer == Answer.SESSION && offerSession) q.kinds.forEach(k -> sessions.grant(caller.session(), e.name(), k, fingerprint));
        } catch (IOException x) {
            throw new DbmcpException(ErrorCode.INTERNAL_ERROR, "The SQL waiting for confirmation could not be saved: " + x.getMessage());
        } finally {
            form.unlock();
            deletePending(file);
        }
        // If the settings changed while waiting for the answer, this is no longer what was approved.
        if (!Approvals.fingerprint(databases.approved(e.name())).equals(fingerprint))
            throw new DbmcpException(ErrorCode.CONFIG_CHANGED, "The connection's settings changed during the confirmation. Run it again", "db-mcp connection review " + e.name());
    }

    /** Waits for the answer. If stopped while waiting, gives up even if the form is still open. */
    private static Answer answer(Caller caller, String message, boolean offerSession) {
        CompletableFuture<Answer> answer = new CompletableFuture<>();
        caller.cancellation().onCancel(() -> answer.complete(Answer.NO_ANSWER));
        Thread.ofVirtual().start(() -> {
            try {
                answer.complete(caller.approver().ask(message, offerSession));
            } catch (RuntimeException x) {
                System.err.println("db-mcp: could not show the confirmation form: " + x);
                answer.complete(Answer.NO_ANSWER);
            }
        });
        return answer.join();
    }

    // ---- Files with the SQL waiting for confirmation ----

    private Path savePending(String text) throws IOException {
        Path p = home.pending().resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".sql");
        SecureFiles.write(p, text);
        return p;
    }

    private static void deletePending(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException x) {
            // Cleaned up at the next start.
        }
    }

    /** Deletes what was left from earlier runs. Keeps the files of other DB MCP processes that are running at the same time. */
    void cleanUp() {
        Instant old = Instant.now().minus(1, ChronoUnit.HOURS);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(home.pending(), "*.sql")) {
            for (Path f : files) if (Files.getLastModifiedTime(f).toInstant().isBefore(old)) Files.deleteIfExists(f);
        } catch (IOException e) {
            // What remains does not affect how DB MCP works.
        }
    }
}
