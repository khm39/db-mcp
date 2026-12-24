package com.kuraft.dbmcp.core.worker;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** The databases used in the tests, and their drivers. PostgreSQL and MySQL start in containers when used. For SQLite and H2, each test creates a file. */
public enum TestDb {
    PG("postgresql", "org.postgresql.Driver", "postgresql"),
    MY("mysql-connector-j", "com.mysql.cj.jdbc.Driver", "mysql"),
    SQLITE("sqlite-jdbc", "org.sqlite.JDBC", "sqlite"),
    H2("h2", "org.h2.Driver", "h2");

    private static final AtomicInteger FRESH = new AtomicInteger();

    public final String driverClass, profile;
    private final String artifact;
    private ClassLoader loader;

    TestDb(String artifact, String driverClass, String profile) {
        this.artifact = artifact;
        this.driverClass = driverClass;
        this.profile = profile;
    }

    /** The jars for the tests that the build prepared, including the other jars that the drivers need. */
    public static List<Path> jars() { return paths("db-mcp.test.drivers"); }

    public static Path workerJar() { return paths("db-mcp.test.workerJar").getFirst(); }

    private static List<Path> paths(String property) {
        String value = System.getProperty(property);
        if (value == null) throw new IllegalStateException(property + " is not set. Run the tests with Gradle");
        return Stream.of(value.split(File.pathSeparator)).map(Path::of).toList();
    }

    public Path jarPath() {
        return jars().stream().filter(p -> p.getFileName().toString().matches(artifact + "-\\d.*\\.jar")).findFirst().orElseThrow();
    }

    /** The shared database with the prepared tables. */
    public String url() {
        return switch (this) {
            case PG -> Containers.postgresUrl("shop");
            case MY -> Containers.mysqlUrl();
            case SQLITE, H2 -> throw new IllegalStateException("For " + this + ", each test creates a file");
        };
    }

    /** A PostgreSQL database with the prepared tables that is new for every call. Changing it does not affect other tests. */
    public static String freshPostgresUrl() throws Exception {
        String name = "shop_" + FRESH.incrementAndGet();
        synchronized (FRESH) {
            PG.run(Containers.postgresUrl("postgres"), Containers.ADMIN, Containers.ADMIN_PASSWORD, "CREATE DATABASE " + name + " TEMPLATE shop");
        }
        return Containers.postgresUrl(name);
    }

    static Path work() { return Path.of("build", "work").toAbsolutePath(); }

    public static String sha256(Path p) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Loads the driver inside the tests themselves and runs SQL. Used to prepare databases. */
    public java.sql.Connection connect(String url, String user, String password) throws Exception {
        java.util.Properties p = new java.util.Properties();
        if (!user.isEmpty()) p.setProperty("user", user);
        p.setProperty("password", password);
        return ((java.sql.Driver) loader().loadClass(driverClass).getDeclaredConstructor().newInstance()).connect(url, p);
    }

    private synchronized ClassLoader loader() throws IOException {
        if (loader == null) loader = new java.net.URLClassLoader(new java.net.URL[] {jarPath().toUri().toURL()}, ClassLoader.getPlatformClassLoader());
        return loader;
    }

    public void run(String url, String user, String password, String... sqls) throws Exception {
        try (java.sql.Connection c = connect(url, user, password); java.sql.Statement s = c.createStatement()) {
            for (String sql : sqls) s.execute(sql);
        }
    }

    public Map<String, Object> hello() {
        return Map.of("type", "hello", "protocol", 1, "profile", profile, "driverClass", driverClass,
                "jars", List.of(Map.of("path", jarPath().toString(), "sha256", sha256(jarPath()))));
    }

    public WorkerProcess start(String url, String user, String password) throws Exception {
        return new WorkerProcess(workerJar(), hello(),
                Map.of("type", "configure", "url", url, "user", user, "password", password), Duration.ofSeconds(2), work());
    }

    public WorkerProcess start(String user) throws Exception {
        return start(url(), user, user.equals("rw") ? "rw-secret-pw" : "ro-secret-pw");
    }
}
