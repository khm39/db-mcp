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
 * Records each call in logs as one line of JSON. Each process writes to its own file.
 * The parameters of changes and the earlier rows are data from the database, so they go to separate files in changes and are kept only for a short time.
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

    /** Creates the file for one change and writes the first line. The driver process appends the earlier rows from the second line on, before the commit. */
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

    /** Deletes the folders for dates past the retention period. Leaves anything whose name is not a date. */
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
            // Reading and writing can go on even if the deletion fails.
        }
    }

    /** Keeps the folder if it contains other files. */
    private static void deleteDay(Path day) {
        try (Stream<Path> files = Files.list(day)) {
            for (Path f : files.filter(f -> f.toString().endsWith(".jsonl")).toList()) Files.deleteIfExists(f);
            Files.deleteIfExists(day);
        } catch (IOException e) {
            // If one day cannot be deleted, still delete the others.
        }
    }
}
