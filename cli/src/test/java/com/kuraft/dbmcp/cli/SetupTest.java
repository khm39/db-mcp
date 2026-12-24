package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.Setup.Client;
import com.kuraft.dbmcp.core.config.Home;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SetupTest {
    private static final String OTHER = "{\"mcpServers\":{\"db-mcp\":{\"command\":\"/other/server\"}}}";

    @TempDir Path dir;
    private Path settings, registrations;
    private Setup setup;
    private final List<String> out = new ArrayList<>();

    /** There are only the permission rules and hooks, but no registration with Claude Code. */
    @BeforeEach void onlyRulesAndHooks() throws Exception {
        Home home = new Home(dir.resolve(".db-mcp"));
        settings = Files.createDirectories(dir.resolve(".claude")).resolve("settings.json");
        registrations = dir.resolve(".claude.json");
        var root = JsonFile.parse("");
        new ClaudeSettings(root, "~/.db-mcp").add();
        Files.writeString(settings, JsonFile.text(root));
        setup = new Setup(home, Map.of(), dir, null);
    }

    private Terminal yes() {
        return new Terminal() {
            @Override public void print(String line) { out.add(line); }
            @Override public String line(String question) { return "y"; }
            @Override public char[] password(String question) { throw new AssertionError(question); }
        };
    }

    @Test void checkReportsARegistrationThatWasLeftHalfDone() throws Exception {
        assertFalse(setup.check(Set.of(), out::add));
        assertTrue(out.contains("✗ Some settings for Claude Code are missing"), out.toString());
    }

    @Test void installFailsWhenTheAppIsNotReady() throws Exception {
        Files.writeString(registrations, "{\"mcpServers\":{\"db-mcp\":{\"command\":\"" + dir.resolve(".db-mcp/bin/db-mcp") + "\",\"args\":[\"serve\"]}}}");
        assertFalse(setup.install(Set.of(Client.CLAUDE_CODE), (q, fallback) -> true, out::add), "the program is not installed");
        assertTrue(setup.install(Set.of(Client.OTHER), (q, fallback) -> true, out::add));
    }

    @Test void anotherServerWithOurNameStopsInstallingButNotRemoving() throws Exception {
        Files.writeString(registrations, OTHER);
        String before = Files.readString(settings);
        assertThrows(Terminal.Stop.class, () -> setup.install(Set.of(Client.CLAUDE_CODE), (q, fallback) -> true, out::add));
        assertEquals(before, Files.readString(settings));
        setup.remove(Set.of(), yes());
        assertEquals(JsonFile.parse("{}"), JsonFile.parse(Files.readString(settings)));
        assertEquals(OTHER, Files.readString(registrations), "the registration of the other server is left alone");
    }

    @Test void aBrokenFileOfAnotherAppDoesNotTrapTheRegistration() throws Exception {
        Path desktop = ClaudeDesktop.files(System.getProperty("os.name"), Map.of(), dir).getFirst();
        Files.createDirectories(desktop.getParent());
        Files.writeString(desktop, "{");
        Terminal.Stop x = assertThrows(Terminal.Stop.class, () -> setup.remove(Set.of(), yes()));
        assertTrue(x.getMessage().contains("--client") && x.getMessage().contains("claude-code"), x.getMessage());
        setup.remove(Set.of(Client.CLAUDE_CODE), yes());
        assertEquals(JsonFile.parse("{}"), JsonFile.parse(Files.readString(settings)));
    }
}
