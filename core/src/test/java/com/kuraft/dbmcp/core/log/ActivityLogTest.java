package com.kuraft.dbmcp.core.log;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.config.Home;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ActivityLogTest {
    /** Even if one day contains other files, deletes the other old days. */
    @Test void purgesEveryOldDay(@TempDir Path dir) throws Exception {
        Home home = new Home(dir.resolve("home"));
        home.create();
        for (int i = 20; i < 30; i++) {
            Path day = Files.createDirectories(home.changes().resolve(LocalDate.now().minusDays(i).toString()));
            Files.writeString(day.resolve("a.jsonl"), "{}\n");
            if (i % 2 == 0) Files.writeString(day.resolve(".DS_Store"), "x");
        }
        Path recent = Files.createDirectories(home.changes().resolve(LocalDate.now().minusDays(3).toString()));
        Files.writeString(recent.resolve("a.jsonl"), "{}\n");
        new ActivityLog(home).purge(90, 14);
        try (var files = Files.walk(home.changes())) {
            assertEquals(java.util.List.of(recent.resolve("a.jsonl")), files.filter(p -> p.toString().endsWith(".jsonl")).toList());
        }
        try (var days = Files.list(home.changes())) { assertEquals(6, days.count(), "other files are left alone"); }
    }
}
