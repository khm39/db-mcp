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

/** してよい操作かを決める。必要なら、人に確認する。決めた結果は、記録の decision に書く。 */
final class Guard {
    /** フォームの1行の幅。Claude Codeのフォームは3行までなので、折り返さない長さにする。 */
    private static final int LINE = 74;

    private final Databases databases;
    private final Accounts accounts;
    private final Sessions sessions;
    private final Home home;
    /** フォームは1つずつ出す。 */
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
                throw new DbmcpException(ErrorCode.NOT_PERMITTED, "接続先 " + e.name() + " では「" + k.label + "」が禁止されています");
            }
    }

    /** 確認なしで読んでよいか。人には尋ねない。 */
    boolean readsFreely(Caller caller, Entry e) {
        return permission(e, SqlKind.READ) == Permission.ALLOW || granted(caller, e, Set.of(SqlKind.READ), Approvals.fingerprint(e));
    }

    /** 読み取りの内容。sql が null なら、表の情報など決まった読み取りで、what に説明を入れる。 */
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
        // 間違ったSQLのために人を呼ばない。
        if (reading.sql != null && accounts.canPrepare(e)) databases.read(caller, e, Map.of("type", "prepare", "sql", reading.sql));
        ask(caller, e, new Question(Set.of(SqlKind.READ), "読み取りを実行します" + (unverified ? "（書き込めないアカウントとは未確認）" : ""), reading.what,
                reading.sql, List.of(reading.parameters), null, List.of()), fingerprint, record);
    }

    /** この会話で、すべての種類が許可済みか。危険な変更と表定義の変更は、いつも確認する。 */
    boolean granted(Caller caller, Entry e, Set<SqlKind> kinds, String fingerprint) {
        return kinds.stream().allMatch(k -> sessionable(k) && sessions.granted(caller.session(), e.name(), k, fingerprint));
    }

    private static boolean sessionable(SqlKind k) { return k == SqlKind.READ || k == SqlKind.CHANGE; }

    void requireForm(Caller caller, Map<String, Object> record) throws DbmcpException {
        if (caller.approver().available()) return;
        record.put("decision", "unavailable");
        throw new DbmcpException(ErrorCode.APPROVAL_UNAVAILABLE, "この操作には利用者の確認が要りますが、このアプリは確認のフォームに対応していません");
    }

    /**
     * 人への確認。action は何をするか。sql は全文を見せるSQLで、なければ null にして target に対象の説明を入れる。
     * warnings は、試したときにDBが返した知らせ。
     */
    record Question(Set<SqlKind> kinds, String action, String target, String sql, List<List<Object>> parameterSets, String reason, List<String> warnings) {
        String message(Entry e, String file) {
            String head = e.name() + "（" + e.config().environment().label + "）で" + action;
            // 行数などの大事な部分は、知らせのために切らない。
            String withWarning = warnings.isEmpty() ? head : Text.oneLine(head + "。" + warnings.getFirst(), LINE);
            if (withWarning.startsWith(head)) head = withWarning;
            String message = head + "\n" + Text.oneLine(sql == null ? target : sql, LINE);
            if (file == null) return message;
            return message + "\nSQLの全文" + (warnings.isEmpty() ? "" : "とDBの知らせ" + warnings.size() + "件") + ": " + file;
        }

        String file(Entry e) {
            StringBuilder b = new StringBuilder("-- 接続先: ").append(e.name()).append('\n');
            if (reason != null) b.append("-- 理由: ").append(comment(reason)).append('\n');
            warnings.forEach(w -> b.append("-- DBの知らせ: ").append(comment(w)).append('\n'));
            for (List<Object> set : parameterSets)
                if (!set.isEmpty()) b.append("-- パラメータ: ").append(Frames.JSON.writeValueAsString(set)).append('\n');
            return b.append(sql).append('\n').toString();
        }

        private static String comment(String text) { return text.strip().replaceAll("\\s+", " "); }
    }

    void ask(Caller caller, Entry e, Question q, String fingerprint, Map<String, Object> record) throws DbmcpException {
        Path file = null;
        form.lock();
        try {
            caller.cancellation().check();
            // 待っている間に、前の答えで許可されたかもしれない。
            if (granted(caller, e, q.kinds, fingerprint)) {
                record.put("decision", "session");
                return;
            }
            if (q.sql != null) file = savePending(q.file(e));
            boolean offerSession = caller.session() != null && q.kinds.stream().allMatch(Guard::sessionable);
            Answer answer = answer(caller, q.message(e, file == null ? null : home.display(file)), offerSession);
            record.put("decision", switch (answer) {
                case ONCE -> "once";
                case SESSION -> "session";
                case DENIED, DECLINED -> "declined";
                case NO_ANSWER -> "noAnswer";
            });
            caller.cancellation().check();
            if (answer == Answer.DENIED) throw new DbmcpException(ErrorCode.APPROVAL_DECLINED, "利用者が許可しませんでした");
            if (answer == Answer.DECLINED) throw new DbmcpException(ErrorCode.APPROVAL_DECLINED, "利用者が断ったか、アプリが確認のフォームを出さずに断りました");
            if (answer == Answer.NO_ANSWER) throw new DbmcpException(ErrorCode.APPROVAL_DECLINED, "利用者の答えがありませんでした");
            if (answer == Answer.SESSION && offerSession) q.kinds.forEach(k -> sessions.grant(caller.session(), e.name(), k, fingerprint));
        } catch (IOException x) {
            throw new DbmcpException(ErrorCode.INTERNAL_ERROR, "承認待ちのSQLを保存できません: " + x.getMessage());
        } finally {
            form.unlock();
            deletePending(file);
        }
        // 答えを待つ間に設定が変わっていたら、承認した内容とは別のものになる。
        if (!Approvals.fingerprint(databases.approved(e.name())).equals(fingerprint))
            throw new DbmcpException(ErrorCode.CONFIG_CHANGED, "確認の間に、接続先の設定が変わりました。もう一度実行してください", "db-mcp connection review " + e.name());
    }

    /** 答えを待つ。待つ間に止められたら、フォームが開いたままでも待つのをやめる。 */
    private static Answer answer(Caller caller, String message, boolean offerSession) {
        CompletableFuture<Answer> answer = new CompletableFuture<>();
        caller.cancellation().onCancel(() -> answer.complete(Answer.NO_ANSWER));
        Thread.ofVirtual().start(() -> {
            try {
                answer.complete(caller.approver().ask(message, offerSession));
            } catch (RuntimeException x) {
                System.err.println("db-mcp: 確認のフォームを出せませんでした: " + x);
                answer.complete(Answer.NO_ANSWER);
            }
        });
        return answer.join();
    }

    // ---- 承認待ちのSQLのファイル ----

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
            // 次の起動時に片付ける。
        }
    }

    /** 前の起動のときに残ったものを消す。同時に動くほかのDB MCPのものは残す。 */
    void cleanUp() {
        Instant old = Instant.now().minus(1, ChronoUnit.HOURS);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(home.pending(), "*.sql")) {
            for (Path f : files) if (Files.getLastModifiedTime(f).toInstant().isBefore(old)) Files.deleteIfExists(f);
        } catch (IOException e) {
            // 残っていても動きには影響しない。
        }
    }
}
