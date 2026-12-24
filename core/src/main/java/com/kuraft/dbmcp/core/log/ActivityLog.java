package com.kuraft.dbmcp.core.log;

import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 1回の呼び出しを、1行のJSONで logs に残す。プロセスごとに別のファイルへ書く。
 * 変更のパラメータと変更前の行はDBの中身なので、changes の別のファイルに分け、短い間だけ残す。
 */
public final class ActivityLog {
    private final Home home;
    private final String file;

    public ActivityLog(Home home) {
        this.home = home;
        this.file = ProcessHandle.current().pid() + "-" + Long.toString(System.currentTimeMillis(), 36) + ".jsonl";
    }

    public synchronized void write(Map<String, ?> record) throws IOException {
        Path target = today(home.logs()).resolve(file);
        if (!Files.exists(target)) {
            Files.createFile(target);
            SecureFiles.restrict(target, false);
        }
        Files.writeString(target, Frames.JSON.writeValueAsString(record) + "\n", StandardOpenOption.APPEND);
    }

    /** 変更1件のファイルを作り、1行目を書く。2行目からの変更前の行は、ドライバ用プロセスが確定の前に書き足す。 */
    public Path createChange(String callId, Map<String, ?> firstLine) throws IOException {
        Path target = today(home.changes()).resolve(callId + ".jsonl");
        SecureFiles.write(target, Frames.JSON.writeValueAsString(firstLine) + "\n");
        return target;
    }

    private static Path today(Path root) throws IOException {
        Path dir = root.resolve(LocalDate.now().toString());
        if (!Files.exists(dir)) SecureFiles.createDirectory(dir);
        return dir;
    }

    public void purge(int logDays, int changeDays) {
        purge(home.logs(), logDays);
        purge(home.changes(), changeDays);
    }

    /** 保存日数を過ぎた日付のフォルダを消す。日付の名前でないものには触れない。 */
    private static void purge(Path root, int keepDays) {
        LocalDate limit = LocalDate.now().minusDays(keepDays);
        try (DirectoryStream<Path> days = Files.newDirectoryStream(root)) {
            for (Path day : days) {
                try {
                    if (!LocalDate.parse(day.getFileName().toString()).isBefore(limit)) continue;
                } catch (DateTimeParseException e) {
                    continue;
                }
                deleteDay(day);
            }
        } catch (IOException e) {
            // 消せなくても、読み書きは続けられる。
        }
    }

    /** ほかのファイルが混ざっていれば、フォルダは残す。 */
    private static void deleteDay(Path day) {
        try (Stream<Path> files = Files.list(day)) {
            for (Path f : files.filter(f -> f.toString().endsWith(".jsonl")).toList()) Files.deleteIfExists(f);
            Files.deleteIfExists(day);
        } catch (IOException e) {
            // 1日分を消せなくても、ほかの日は消す。
        }
    }
}
