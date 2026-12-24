package com.kuraft.dbmcp.core.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The locations inside ~/.db-mcp. */
public record Home(Path root) {
    /** The environment variable DB_MCP_HOME selects another location, for example in tests. */
    public static Home standard() {
        String other = System.getenv("DB_MCP_HOME");
        return new Home(other == null || other.isBlank() ? Path.of(System.getProperty("user.home"), ".db-mcp") : Path.of(other).toAbsolutePath());
    }

    public Path app() { return root.resolve("app"); }
    public Path bin() { return root.resolve("bin"); }
    public Path drivers() { return root.resolve("drivers"); }
    public Path settings() { return root.resolve("config/settings.toml"); }
    public Path driverConfigs() { return root.resolve("config/drivers"); }
    public Path connectionConfigs() { return root.resolve("config/connections"); }
    public Path connectionConfig(String name) { return connectionConfigs().resolve(name + ".toml"); }
    public Path driverConfig(String name) { return driverConfigs().resolve(name + ".toml"); }
    public Path secrets() { return root.resolve("secrets"); }
    public Path vault() { return secrets().resolve("vault.json"); }
    public Path state() { return root.resolve("state"); }
    /** Temporary files of the driver processes. They can contain data from the database, so they are kept where others cannot see them. */
    public Path work() { return state().resolve("work"); }
    public Path pending() { return root.resolve("pending"); }
    public Path logs() { return root.resolve("logs"); }
    /** The parameters of changes and the earlier rows. They are data from the database, so they are kept apart from logs and only for a short time. */
    public Path changes() { return root.resolve("changes"); }

    public void create() throws IOException {
        for (Path p : List.of(root, app(), bin(), drivers(), root.resolve("config"), driverConfigs(), connectionConfigs(), secrets(), state(), pending(), logs(), changes()))
            SecureFiles.createDirectory(p);
    }

    /** The short form to show on the screen. */
    public String display(Path p) {
        Path user = Path.of(System.getProperty("user.home"));
        return p.startsWith(user) ? "~/" + user.relativize(p).toString().replace('\\', '/') : p.toString();
    }

    public boolean exists() { return Files.isDirectory(root); }
}
