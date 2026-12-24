package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.log.ActivityLog;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogViewTest {
    @TempDir Path dir;

    String shown(Object... more) throws Exception {
        Home home = new Home(dir.resolve("home" + System.nanoTime()));
        home.create();
        Map<String, Object> r = new LinkedHashMap<>(Map.of("time", OffsetDateTime.now().toString(), "callId", "c", "connection", "dev", "tool", "execute_sql_change", "elapsedMs", 1));
        for (int i = 0; i < more.length; i += 2) r.put((String) more[i], more[i + 1]);
        new ActivityLog(home).write(r);
        List<String> lines = new ArrayList<>();
        LogView.show(home, new LogView.Filter(null, LocalDate.now(), 50, false), lines::add);
        return String.join("\n", lines);
    }

    /** The AI can also write anything as the name of a connection. */
    @Test void controlCharactersCannotReachTheTerminal() throws Exception {
        String s = shown("connection", "x\u001b[2J\r\u001b]0;t\u0007", "sql", "SELECT \u001b[31m1", "reason", "\u001b[1A");
        assertFalse(s.chars().anyMatch(c -> c < 0x20 && c != '\n'), s);
    }

    @Test void onlyAKnownRollbackIsShownAsOne() throws Exception {
        assertTrue(shown("changedRows", 3, "committed", false).contains("changed rows: 3 (rolled back)"));
        assertTrue(shown("changedRows", 3, "committed", true).contains("changed rows: 3  "));
        assertFalse(shown("changedRows", 3, "error", "OUTCOME_UNKNOWN").contains("rolled back"));
    }
}
