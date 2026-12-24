package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.App.Plan;
import com.kuraft.dbmcp.cli.App.Registration;
import com.kuraft.dbmcp.cli.JsonFile.UnusableException;
import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.config.Home;
import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** db-mcp setup. Installs the program in ~/.db-mcp and registers it with the chosen apps. */
final class Setup {
    /** Where to register. other only prints the settings and writes nothing. */
    enum Client {
        CLAUDE_CODE("claude-code"), CLAUDE_DESKTOP("claude-desktop"), OTHER("other");

        final String key;

        Client(String key) { this.key = key; }

        /** The name used in arguments. */
        @Override public String toString() { return key; }
    }

    private final Home home;
    private final Program program;
    /** The apps whose settings DB MCP can write directly. */
    private final Map<Client, App> apps = new EnumMap<>(Client.class);

    Setup(Home home, Map<String, String> env, Path userHome, Path runningJar) throws IOException {
        this.home = home;
        this.program = new Program(home, runningJar);
        apps.put(Client.CLAUDE_CODE, new ClaudeCode(home, program, env, userHome));
        apps.put(Client.CLAUDE_DESKTOP, new ClaudeDesktop(home, program, ClaudeDesktop.files(System.getProperty("os.name"), env, userHome)));
    }

    // ---- Checking ----

    /** True if nothing is missing. Writes nothing. If clients is empty, checks only the apps that are registered. */
    boolean check(Set<Client> clients, Consumer<String> out) throws IOException {
        boolean ok = program.installed();
        out.accept(ok ? "✓ The program is in " + home.display(home.root()) : "✗ The program is not installed in " + home.display(home.root()));
        boolean any = false;
        for (Map.Entry<Client, App> e : apps.entrySet()) {
            if (!clients.isEmpty() && !clients.contains(e.getKey())) continue;
            App app = e.getValue();
            try {
                Registration r = app.registration();
                // If only the registration is missing but rules or registrations in other files remain, report it as a setup that stopped partway.
                if (r == Registration.MISSING && clients.isEmpty() && app.remove().empty()) {
                    out.accept("- Not registered with " + app.label());
                    continue;
                }
                any = true;
                ok &= check(app, r, out);
            } catch (UnusableException x) {
                any = true;
                ok = false;
                out.accept("✗ " + app.label() + ": " + x.getMessage());
            }
        }
        if (clients.contains(Client.OTHER)) out.accept("- The registration with other apps cannot be checked from here");
        return ok && (any || !clients.isEmpty());
    }

    private static boolean check(App app, Registration r, Consumer<String> out) throws IOException, UnusableException {
        if (r == Registration.OTHER) {
            out.accept("✗ Another server is registered with " + app.label() + " under the name " + Program.NAME);
            return false;
        }
        Plan missing = app.install();
        out.accept(missing.empty() ? "✓ Registered with " + app.label() : "✗ Some settings for " + app.label() + " are missing");
        missing.steps().forEach(s -> out.accept("    " + s));
        app.advice().forEach(out);
        return missing.empty();
    }

    // ---- Installing and removing ----

    /** Asks about each app in turn. */
    Set<Client> choose(Terminal t) throws IOException {
        Set<Client> r = EnumSet.noneOf(Client.class);
        t.print("Choose the apps that will use DB MCP.");
        for (Map.Entry<Client, App> e : apps.entrySet())
            if (t.confirm("  Register with " + e.getValue().label() + "?", e.getValue().present())) r.add(e.getKey());
        if (t.confirm("  Show settings to paste into another app?", r.isEmpty())) r.add(Client.OTHER);
        if (r.isEmpty()) throw new Stop("Stopped. Nothing was written");
        return r;
    }

    /** Shows the changes, and makes them if confirmed returns true. True if DB MCP is registered with the chosen apps. */
    boolean install(Set<Client> clients, Confirmation confirmed, Consumer<String> out) throws IOException {
        Map<App, Plan> plans = new LinkedHashMap<>();
        for (Map.Entry<Client, App> e : apps.entrySet()) if (clients.contains(e.getKey())) plans.put(e.getValue(), plan(e.getValue(), Setup::installPlan));
        boolean copy = program.needsCopy();
        if (copy || plans.values().stream().anyMatch(p -> !p.empty())) {
            out.accept("The following will be done.");
            if (copy) out.accept("  Install the program in " + home.display(home.root()) + " (" + home.display(program.script()) + ")");
            print(plans, out);
            if (!confirmed.ask("Continue?", true)) throw new Stop("Stopped. Nothing was written");
            home.create();
            if (copy) program.copy();
            for (Plan p : plans.values()) p.apply(out);
            out.accept("");
        } else if (!plans.isEmpty()) {
            out.accept("There is nothing to change. Everything is already set up.");
        }
        boolean ok = plans.isEmpty() || check(EnumSet.copyOf(clients), out);
        if (ok && !plans.isEmpty())
            out.accept("Done. Restart the registered apps to use DB MCP.\nNext, add a connection with " + home.display(program.script()) + " connection add.");
        if (clients.contains(Client.OTHER)) OtherApps.settings(program).forEach(out);
        return ok;
    }

    interface Confirmation { boolean ask(String question, boolean fallback); }

    /** If clients is empty, removes the registration from all registered apps. */
    void remove(Set<Client> clients, Terminal t) throws IOException {
        Map<App, Plan> plans = new LinkedHashMap<>();
        for (Map.Entry<Client, App> e : apps.entrySet()) {
            if (!clients.isEmpty() && !clients.contains(e.getKey())) continue;
            Plan p;
            try {
                p = plan(e.getValue(), App::remove);
            } catch (Stop x) {
                // Broken settings of an app that is not in use should not prevent removing the registration from the others.
                if (!clients.isEmpty()) throw x;
                throw new Stop(x.getMessage() + "\nTo remove it only from the other apps, add --client to --remove, as in --client "
                        + String.join(",", apps.keySet().stream().filter(c -> c != e.getKey()).map(Client::toString).toList()));
            }
            if (!p.empty()) plans.put(e.getValue(), p);
        }
        if (plans.isEmpty()) {
            t.print("There is nothing to remove");
            return;
        }
        t.print("The following will be removed. Connections and passwords (" + home.display(home.root()) + ") are kept.");
        print(plans, t::print);
        if (!t.confirm("Continue?", false)) throw new Stop("Stopped. Nothing was written");
        for (Plan p : plans.values()) p.apply(t::print);
        t.print("Removed");
    }

    private static void print(Map<App, Plan> plans, Consumer<String> out) {
        plans.forEach((app, p) -> {
            if (p.empty()) return;
            out.accept("  " + app.label());
            p.steps().forEach(s -> out.accept("    " + s));
        });
    }

    private interface Planner { Plan of(App app) throws IOException, UnusableException; }

    /** Does not overwrite another server with the same name. When removing, the rest can be removed without touching it, so that does not stop. */
    private static Plan installPlan(App app) throws IOException, UnusableException {
        if (app.registration() == Registration.OTHER)
            throw new Stop("Another server is registered with " + app.label() + " under the name " + Program.NAME + ". Nothing was written.\nFirst remove the registration of that server");
        return app.install();
    }

    /** If the settings of any app cannot be changed, stops before writing to any app. */
    private static Plan plan(App app, Planner planner) throws IOException {
        try {
            return planner.of(app);
        } catch (UnusableException e) {
            throw new Stop("The settings of " + app.label() + " cannot be changed, so nothing was written: " + e.getMessage());
        }
    }
}
