package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.App.Registration;
import com.kuraft.dbmcp.core.config.Home;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClaudeDesktopTest {
    private static final String FILE = "claude_desktop_config.json";

    @TempDir Path dir;

    private ClaudeDesktop app(Path... files) {
        Home home = new Home(dir.resolve(".db-mcp"));
        return new ClaudeDesktop(home, new Program(home, null), List.of(files));
    }

    private List<Path> windows() throws Exception {
        return ClaudeDesktop.files("Windows 11", Map.of("APPDATA", dir.resolve("roaming").toString(), "LOCALAPPDATA", dir.resolve("local").toString()), dir);
    }

    @Test void findsTheFileOnEachSystem() throws Exception {
        assertEquals(List.of(dir.resolve("Library/Application Support/Claude").resolve(FILE)), ClaudeDesktop.files("Mac OS X", Map.of(), dir));
        assertEquals(List.of(dir.resolve(".config/Claude").resolve(FILE)), ClaudeDesktop.files("Linux", Map.of(), dir));
        assertEquals(List.of(dir.resolve("x/Claude").resolve(FILE)), ClaudeDesktop.files("Linux", Map.of("XDG_CONFIG_HOME", dir.resolve("x").toString()), dir));

        Path documented = dir.resolve("roaming/Claude").resolve(FILE);
        assertEquals(List.of(documented), windows());
        Path store = Files.createDirectories(dir.resolve("local/Packages/Claude_abc/LocalCache/Roaming/Claude")).resolve(FILE);
        assertEquals(List.of(store), windows());
        Files.createDirectories(documented.getParent());
        Files.createDirectories(dir.resolve("local/Packages/Other_abc/LocalCache/Roaming/Claude"));
        Path data = Files.createDirectories(dir.resolve("local/Claude-Data/claude_abc")).resolve(FILE);
        assertEquals(List.of(documented, store, data), windows());
    }

    @Test void writesOnlyTheFilesThatLackTheRegistration() throws Exception {
        Path a = dir.resolve("a.json"), b = dir.resolve("new/b.json");
        app(a).install().apply(x -> {});
        ClaudeDesktop both = app(a, b);
        assertEquals(Registration.MISSING, both.registration());
        App.Plan plan = both.install();
        assertFalse(Files.exists(b), "showing the changes writes nothing");
        String done = Files.readString(a);
        plan.apply(x -> {});
        assertEquals(done, Files.readString(a));
        assertEquals(done, Files.readString(b));
        assertEquals(Registration.OK, both.registration());
        assertTrue(both.install().empty());
        both.remove().apply(x -> {});
        assertEquals(Registration.MISSING, both.registration());
        assertTrue(both.remove().empty());
    }

    @Test void leavesFilesItDoesNotUnderstand() throws Exception {
        Path f = dir.resolve(FILE);
        for (String bad : new String[] {"{\"mcpServers\":", "[]", "{\"mcpServers\": []}"}) {
            Files.writeString(f, bad);
            JsonFile.UnusableException e = assertThrows(JsonFile.UnusableException.class, () -> app(f).install(), bad);
            assertTrue(e.getMessage().startsWith(f + ": "), e.getMessage());
            assertEquals(bad, Files.readString(f));
        }
        Files.writeString(f, "{\"mcpServers\": {\"db-mcp\": {\"command\": \"/other/db-mcp\", \"args\": [\"serve\"]}}}");
        assertEquals(Registration.OTHER, app(f).registration());
    }

    @Test void readsFilesThatStartWithAByteOrderMark() throws Exception {
        Path f = dir.resolve(FILE);
        Files.writeString(f, "\uFEFF{\"a\": 1}");
        app(f).install().apply(x -> {});
        assertEquals(Registration.OK, app(f).registration());
        assertEquals(1, JsonFile.parse(Files.readString(f)).get("a").intValue());
    }

    @Test void stopsWhenTheAppRewritesTheFileMeanwhile() throws Exception {
        Path f = dir.resolve(FILE);
        Files.writeString(f, "{}");
        App.Plan plan = app(f).install();
        Files.writeString(f, "{\"a\": 1}");
        assertThrows(Terminal.Stop.class, () -> plan.apply(x -> {}));
        assertEquals("{\"a\": 1}", Files.readString(f));
    }

    @Test void writesOnceWhenTwoPathsLeadToTheSameFile() throws Exception {
        Path real = Files.createDirectories(dir.resolve("real")), link = Files.createSymbolicLink(dir.resolve("link"), real);
        ClaudeDesktop both = app(real.resolve(FILE), link.resolve(FILE));
        both.install().apply(x -> {});
        assertEquals(Registration.OK, both.registration());
        both.remove().apply(x -> {});
        assertEquals(Registration.MISSING, both.registration());
    }

    /** Replacing characters that cannot be read and writing them back would damage the settings of other servers. */
    @Test void leavesFilesThatAreNotUtf8() throws Exception {
        Path f = dir.resolve(FILE);
        byte[] before = "{\"mcpServers\": {\"x\": {\"command\": \"C:/\u00e9\"}}}".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        Files.write(f, before);
        assertThrows(JsonFile.UnusableException.class, () -> app(f).install());
        assertArrayEquals(before, Files.readAllBytes(f));
    }
}
