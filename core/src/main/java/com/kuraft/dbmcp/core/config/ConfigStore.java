package com.kuraft.dbmcp.core.config;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Reads the settings files. Reads them again on every call, so changes take effect without a restart. */
public final class ConfigStore {
    private final Home home;

    /** Either config or problems is set. */
    public record Entry(String name, ConnectionConfig config, DriverConfig driver, List<String> problems) {
        public boolean usable() { return problems.isEmpty(); }
    }

    public ConfigStore(Home home) { this.home = home; }

    public Home home() { return home; }

    public Settings settings() { return Settings.load(home); }

    public Map<String, Entry> connections() {
        Settings settings = settings();
        Map<String, Entry> r = new TreeMap<>();
        for (Path file : files(home.connectionConfigs())) {
            Entry e = entry(file, settings);
            r.put(e.name, e);
        }
        return r;
    }

    private Entry entry(Path file, Settings settings) {
        String name = stem(file);
        List<String> problems = new ArrayList<>();
        // Running without being able to read the limits and so on could be looser than what the person intended.
        settings.problems().forEach(p -> problems.add("settings.toml: " + p));
        ConnectionConfig c = problems.isEmpty() ? ConnectionConfig.read(file, name, settings.limits(), problems) : null;
        DriverConfig d = c == null || c.driver().isEmpty() ? null : driver(c.driver(), problems);
        return new Entry(name, c, d, List.copyOf(problems));
    }

    private DriverConfig driver(String name, List<String> problems) {
        Path file = home.driverConfig(name);
        if (!ConnectionConfig.NAME.matcher(name).matches()) {
            problems.add("The name of the driver is not valid");
            return null;
        }
        if (!Files.exists(file)) return null;
        List<String> own = new ArrayList<>();
        DriverConfig d = DriverConfig.read(file, name, own);
        own.forEach(p -> problems.add("Driver " + name + ": " + p));
        return d;
    }

    public Map<String, DriverConfig> drivers() {
        Map<String, DriverConfig> r = new TreeMap<>();
        for (Path file : files(home.driverConfigs())) {
            DriverConfig d = DriverConfig.read(file, stem(file), new ArrayList<>());
            if (d != null) r.put(d.name(), d);
        }
        return r;
    }

    /** Returns a connection that can be used. If its settings contain mistakes, refuses and gives the reason. */
    public Entry connection(String name) throws DbmcpException {
        if (name == null || !ConnectionConfig.NAME.matcher(name).matches() || !Files.exists(home.connectionConfig(name)))
            throw new DbmcpException(ErrorCode.UNKNOWN_CONNECTION, "There is no such connection: " + name);
        Entry e = entry(home.connectionConfig(name), settings());
        if (!e.usable()) throw new DbmcpException(ErrorCode.CONNECTION_DISABLED, "The settings of connection " + name + " contain mistakes: " + String.join(" / ", e.problems));
        if (e.driver == null || !e.driver.installed(home))
            throw new DbmcpException(ErrorCode.DRIVER_NOT_INSTALLED, "The driver " + e.config.driver() + " is missing", "db-mcp driver install " + e.config.driver());
        return e;
    }

    private static List<Path> files(Path dir) {
        List<Path> r = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.toml")) {
            s.forEach(r::add);
        } catch (IOException e) {
            // Without the folder, nothing has been registered yet.
        }
        r.sort(null);
        return r;
    }

    private static String stem(Path file) {
        String n = file.getFileName().toString();
        return n.substring(0, n.length() - ".toml".length());
    }
}
