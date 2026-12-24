package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.UserHome.Output;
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
            t.answer("Register with Claude Code\\?.*: ", "");
            t.answer("Register with Claude Desktop\\?.*: ", "");
            t.answer("Show settings to paste into another app\\?.*: ", "");
            t.answer("Continue\\?", "");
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

        assertFalse(Files.exists(dir.resolve(".config/Claude")), "does not register with an app that is not in use");
        assertEquals(0, home.withoutTerminal("setup", "--check").exit());
        try (Tty again = home.dbmcp("setup", "--client", "claude-code")) {
            again.expect("There is nothing to change");
            again.finish(0);
        }
    }

    /** If everything is given as arguments, it registers even without a terminal. Removing needs a person to confirm in a terminal. */
    @Test void registersWithClaudeDesktopFromArguments() throws Exception {
        UserHome home = UserHome.installed(dir);
        Path config = Files.createDirectories(dir.resolve(".config/Claude")).resolve("claude_desktop_config.json");
        String before = "{\"preferences\": {\"theme\": \"dark\"}, \"mcpServers\": {\"files\": {\"command\": \"files\"}}}";
        Files.writeString(config, before);
        assertEquals(1, home.withoutTerminal("setup", "--client", "claude-desktop").exit(), "nobody is there to confirm");
        assertEquals(before, Files.readString(config));

        Output o = home.withoutTerminal("setup", "--client", "claude-desktop,other", "--yes");
        assertEquals(0, o.exit(), o.err());
        assertTrue(o.out().contains("[mcp_servers.db-mcp]\ncommand = \"" + home.script() + "\""), o.out());
        Map<String, Object> written = UserHome.json(Files.readString(config));
        assertEquals(Map.of("theme", "dark"), written.get("preferences"));
        assertEquals(Map.of("files", Map.of("command", "files"), "db-mcp", Map.of("command", home.script().toString(), "args", List.of("serve"))), written.get("mcpServers"));
        assertEquals(0, home.withoutTerminal("setup", "--check").exit());

        assertEquals(1, home.withoutTerminal("setup", "--remove", "--client", "claude-desktop").exit());
        try (Tty t = home.dbmcp("setup", "--remove", "--client", "claude-desktop")) {
            t.answer("Continue\\?.*: ", "y");
            t.finish(0);
        }
        assertEquals(UserHome.json(before), UserHome.json(Files.readString(config)));
        assertEquals(1, home.withoutTerminal("setup", "--check", "--client", "claude-desktop").exit());
        assertEquals(0, home.withoutTerminal("setup", "--check").exit(), "the registration with Claude Code remains");
    }
}
