package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** db-mcp setup */
class SetupE2eTest {
    private static final String SETTINGS = """
        {
          "model": "opus",
          "permissions": {"deny": ["Read(./.env)"]},
          "hooks": {"PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "command", "command": "true"}]}]}
        }
        """;

    @TempDir Path dir;

    @Test void registersWithClaudeCodeAndKeepsOtherSettings() throws Exception {
        UserHome home = new UserHome(dir);
        Path settings = Files.createDirectories(dir.resolve(".claude")).resolve("settings.json");
        Files.writeString(settings, SETTINGS);
        try (Tty t = home.setup()) {
            t.answer("行いますか", "");
            t.finish(0);
        }

        Map<String, Object> s = UserHome.json(Files.readString(settings));
        assertEquals("opus", s.get("model"));
        assertEquals("Read(./.env)", ((List<?>) ((Map<?, ?>) s.get("permissions")).get("deny")).getFirst());
        assertEquals(2, ((List<?>) ((Map<?, ?>) s.get("hooks")).get("PreToolUse")).size());
        try (Stream<Path> files = Files.list(settings.getParent())) {
            List<Path> backups = files.filter(f -> f.getFileName().toString().matches("settings\\.json\\.db-mcp-.*\\.bak")).toList();
            assertEquals(1, backups.size());
            assertEquals(SETTINGS, Files.readString(backups.getFirst()));
        }
        Map<?, ?> servers = (Map<?, ?>) UserHome.json(Files.readString(dir.resolve(".claude.json"))).get("mcpServers");
        Map<?, ?> server = (Map<?, ?>) servers.get("db-mcp");
        assertEquals(home.script().toString(), server.get("command"));
        assertEquals(List.of("serve"), server.get("args"));

        assertEquals(0, home.withoutTerminal("setup", "--check").exit());
        try (Tty again = home.dbmcp("setup")) {
            again.expect("変えるものはありません");
            again.finish(0);
        }
    }
}
