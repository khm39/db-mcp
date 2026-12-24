package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.JsonFile.UnusableException;
import com.kuraft.dbmcp.core.config.Home;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.node.ObjectNode;

/** Claude Desktop. Writes only the registration to its settings file. It has no permission rules or hooks. */
final class ClaudeDesktop implements App {
    private static final String FILE = "claude_desktop_config.json", SERVERS = "mcpServers";

    private final Home home;
    private final Program program;
    /** The files to write the registration to. There can be several on Windows. */
    private final List<Path> files;

    ClaudeDesktop(Home home, Program program, List<Path> files) {
        this.home = home;
        this.program = program;
        this.files = files;
    }

    /**
     * The locations of the settings file. On Windows, the app is reported to read different places depending on how it was installed and its version,
     * so this returns every one that exists. Writing to a file that is not read does no harm.
     */
    static List<Path> files(String os, Map<String, String> env, Path userHome) throws IOException {
        if (os.startsWith("Mac")) return List.of(userHome.resolve("Library/Application Support/Claude").resolve(FILE));
        if (!os.startsWith("Windows")) return List.of(directory(env, "XDG_CONFIG_HOME", userHome.resolve(".config")).resolve("Claude").resolve(FILE));
        Path documented = directory(env, "APPDATA", userHome.resolve("AppData/Roaming")).resolve("Claude");
        Path local = directory(env, "LOCALAPPDATA", userHome.resolve("AppData/Local"));
        List<Path> found = new ArrayList<>();
        if (Files.isDirectory(documented)) found.add(documented.resolve(FILE));
        for (Path p : packages(local.resolve("Packages")))
            if (Files.isDirectory(p.resolve("LocalCache/Roaming/Claude"))) found.add(p.resolve("LocalCache/Roaming/Claude").resolve(FILE));
        for (Path p : packages(local.resolve("Claude-Data"))) found.add(p.resolve(FILE));
        return found.isEmpty() ? List.of(documented.resolve(FILE)) : found;
    }

    private static Path directory(Map<String, String> env, String name, Path fallback) {
        String s = env.get(name);
        return s == null || s.isBlank() ? fallback : Path.of(s);
    }

    /** The folder when the app was installed as a store package. */
    private static List<Path> packages(Path parent) throws IOException {
        List<Path> r = new ArrayList<>();
        if (!Files.isDirectory(parent)) return r;
        try (DirectoryStream<Path> all = Files.newDirectoryStream(parent, "[Cc]laude_*")) {
            all.forEach(r::add);
        }
        return r;
    }

    @Override public String label() { return "Claude Desktop"; }

    @Override public boolean present() { return files.stream().anyMatch(f -> Files.isDirectory(f.getParent())); }

    /** If even one is missing, the registration counts as missing. */
    @Override public Registration registration() throws IOException, UnusableException {
        Registration all = Registration.OK;
        for (Path f : files) {
            Registration r = program.registration(new JsonFile(f).root);
            if (r == Registration.OTHER) return r;
            if (r == Registration.MISSING) all = r;
        }
        return all;
    }

    @Override public Plan install() throws IOException, UnusableException {
        return plan(Registration.MISSING, "Add the registration to ", root -> JsonFile.object(root, SERVERS).set(Program.NAME, program.entry()));
    }

    @Override public Plan remove() throws IOException, UnusableException {
        return plan(Registration.OK, "Remove the registration from ", root -> JsonFile.object(root, SERVERS).remove(Program.NAME));
    }

    private interface Edit { void apply(ObjectNode root) throws UnusableException; }

    /** Changes only the files whose registration is in this state. */
    private Plan plan(Registration state, String what, Edit edit) throws IOException, UnusableException {
        List<String> steps = new ArrayList<>();
        List<JsonFile> changed = new ArrayList<>();
        for (Path path : files) {
            JsonFile f = new JsonFile(path);
            if (program.registration(f.root) != state || contains(changed, path)) continue;
            try {
                edit.apply(f.root);
            } catch (UnusableException e) {
                throw e.in(path);
            }
            steps.add(what + home.display(path) + " (keeps a copy in the same folder)");
            changed.add(f);
        }
        // While it is open, the app can write back the old settings that it remembers.
        if (!steps.isEmpty()) steps.add("! If Claude Desktop is open, quit it first. If it stays open, the new settings can be lost");
        return new Plan(steps, out -> {
            for (JsonFile f : changed) f.save(out);
        });
    }

    /** Files that look different but are the same, for example because of a link, are written only once. The second time, DB MCP would mistake its own change for another program's. */
    private static boolean contains(List<JsonFile> changed, Path path) throws IOException {
        for (JsonFile f : changed) {
            // For files that do not exist yet, the same folder means the same file.
            boolean written = Files.exists(f.path) && Files.exists(path);
            Path a = written ? f.path : f.path.getParent(), b = written ? path : path.getParent();
            if (Files.exists(a) && Files.exists(b) && (written || f.path.getFileName().equals(path.getFileName())) && Files.isSameFile(a, b)) return true;
        }
        return false;
    }

    @Override public List<String> advice() {
        return List.of("- The chat in Claude Desktop may not show the confirmation form. In that case, DB MCP does not run operations that need confirmation");
    }
}
