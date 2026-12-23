package dbmcp.core.log;

import dbmcp.core.config.Home;
import dbmcp.core.config.SecureFiles;
import dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.stream.Stream;

/** 1回の呼び出しを1行のJSONで残す。プロセスごとに別のファイルへ書く。 */
public final class ActivityLog {
    private final Home home;
    private final String file;

    public ActivityLog(Home home) {
        this.home = home;
        this.file = ProcessHandle.current().pid() + "-" + Long.toString(System.currentTimeMillis(), 36) + ".jsonl";
    }

    public synchronized void write(Map<String, ?> record) throws IOException {
        Path dir = home.logs().resolve(LocalDate.now().toString());
        Path target = dir.resolve(file);
        if (!Files.exists(target)) {
            SecureFiles.createDirectory(dir);
            Files.createFile(target);
            SecureFiles.restrict(target, false);
        }
        Files.write(target, (Frames.JSON.writeValueAsString(record) + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
    }

    /** 保存日数を過ぎた日付のフォルダを消す。日付の名前でないものには触れない。 */
    public void purge(int keepDays) {
        LocalDate limit = LocalDate.now().minusDays(keepDays);
        try (DirectoryStream<Path> days = Files.newDirectoryStream(home.logs())) {
            for (Path day : days) {
                try {
                    if (!LocalDate.parse(day.getFileName().toString()).isBefore(limit)) continue;
                } catch (DateTimeParseException e) {
                    continue;
                }
                try (Stream<Path> files = Files.list(day)) {
                    for (Path f : files.filter(f -> f.toString().endsWith(".jsonl")).toList()) Files.deleteIfExists(f);
                }
                Files.deleteIfExists(day);
            }
        } catch (IOException e) {
            // 消せなくても、読み取りは続けられる。
        }
    }
}
