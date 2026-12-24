package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.JsonFile.UnusableException;
import com.kuraft.dbmcp.core.config.Home;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

/** Claude Code. Besides the registration, sets up permission rules and the hooks that report the ID of the conversation. */
final class ClaudeCode implements App {
    /** The settings that an organization distributes. They take priority over all others. */
    private static final Path MANAGED = Path.of(Program.WINDOWS ? "C:\\Program Files\\ClaudeCode\\managed-settings.json"
            : System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac") ? "/Library/Application Support/ClaudeCode/managed-settings.json"
            : "/etc/claude-code/managed-settings.json");

    private final Home home;
    private final Program program;
    private final Path settings;
    /** The file that holds the registration. DB MCP only reads it, and leaves the writing to the claude command. */
    private final Path registrations;
    /** How the permission rules refer to ~/.db-mcp. */
    private final String homeRule;

    ClaudeCode(Home home, Program program, Map<String, String> env, Path userHome) {
        this.home = home;
        this.program = program;
        String other = env.get("CLAUDE_CONFIG_DIR");
        boolean moved = other != null && !other.isBlank();
        Path directory = moved ? Path.of(other) : userHome.resolve(".claude");
        this.settings = directory.resolve("settings.json");
        this.registrations = moved ? directory.resolve(".claude.json") : userHome.resolve(".claude.json");
        this.homeRule = home.root().startsWith(userHome) ? "~/" + userHome.relativize(home.root()).toString().replace('\\', '/')
                : "//" + home.root().toString().replace('\\', '/').replaceFirst("^/", "");
    }

    @Override public String label() { return "Claude Code"; }

    @Override public boolean present() { return Files.exists(registrations) || Files.isDirectory(settings.getParent()); }

    @Override public Registration registration() throws IOException, UnusableException {
        return program.registration(new JsonFile(registrations).root);
    }

    @Override public Plan install() throws IOException, UnusableException { return plan(registration() == Registration.MISSING ? registerCommand() : null, "Register: ", ClaudeSettings::add); }

    @Override public Plan remove() throws IOException, UnusableException {
        return plan(registration() == Registration.OK ? claude("mcp", "remove", "--scope", "user", Program.NAME) : null, "Unregister: ", ClaudeSettings::remove);
    }

    private interface Edit { void apply(ClaudeSettings s) throws UnusableException; }

    /** command is a claude command, or null if none is needed. */
    private Plan plan(List<String> command, String label, Edit edit) throws IOException, UnusableException {
        JsonFile file = new JsonFile(settings);
        ClaudeSettings s = new ClaudeSettings(file.root, homeRule);
        try {
            edit.apply(s);
        } catch (UnusableException e) {
            throw e.in(settings);
        }
        List<String> steps = new ArrayList<>();
        if (command != null) steps.add(label + String.join(" ", command));
        if (!s.changes.isEmpty()) {
            steps.add("Change " + home.display(settings) + " (keeps a copy in the same folder):");
            s.changes.forEach(c -> steps.add("  " + c));
        }
        return new Plan(steps, out -> {
            if (!s.changes.isEmpty()) file.save(out);
            if (command != null && !run(command)) out.accept("! The claude command could not be run. Type this command yourself:\n  " + String.join(" ", command));
        });
    }

    @Override public List<String> advice() throws IOException {
        List<String> r = new ArrayList<>();
        // If hooks are turned off, "Allow for this session" cannot be used.
        String effect = ". \"Allow for this session\" is not offered, and DB MCP asks every time";
        JsonNode managed = parsed(MANAGED), user = parsed(settings);
        if (user.path("disableAllHooks").asBoolean(false)) r.add("! Claude Code's hooks are turned off by disableAllHooks" + effect);
        if (managed.path("disableAllHooks").asBoolean(false) || managed.path("allowManagedHooksOnly").asBoolean(false))
            r.add("! Hooks are turned off by your organization's settings (" + MANAGED + ")" + effect);
        r.addAll(Sandbox.advice(List.of(managed, user), home.display(settings)));
        return r;
    }

    /** If the file does not exist or cannot be read, treats it as empty. */
    private static JsonNode parsed(Path file) throws IOException {
        try {
            return Files.isReadable(file) ? new JsonFile(file).root : MissingNode.getInstance();
        } catch (UnusableException e) {
            return MissingNode.getInstance();
        }
    }

    private List<String> registerCommand() {
        List<String> c = claude("mcp", "add", "--scope", "user", Program.NAME, "--");
        c.addAll(program.serveCommand());
        return c;
    }

    private static List<String> claude(String... args) {
        List<String> c = new ArrayList<>(Program.WINDOWS ? List.of("cmd", "/c", "claude") : List.of("claude"));
        c.addAll(Arrays.asList(args));
        return c;
    }

    private static boolean run(List<String> command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            if (p.waitFor(60, TimeUnit.SECONDS)) return p.exitValue() == 0;
            p.destroyForcibly();
            return false;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
