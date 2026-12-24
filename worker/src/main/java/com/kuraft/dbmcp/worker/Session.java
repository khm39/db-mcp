package com.kuraft.dbmcp.worker;

import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

/** Runs the requests for one connection in order. Opens a new database connection for each call. */
final class Session {
    private Driver driver;
    private Profile profile;
    private String url;
    private String password = "";
    private final Properties properties = new Properties();

    // Cancellations arrive from another thread.
    private final Object lock = new Object();
    private final java.util.Set<Object> cancelled = new java.util.HashSet<>();
    private final java.util.Set<Object> pending = new java.util.HashSet<>();
    private Object currentId;
    private Statement currentStatement;

    void accepted(Object id) {
        synchronized (lock) { pending.add(id); }
    }

    void cancel(Object id) {
        Statement s;
        synchronized (lock) {
            if (!pending.contains(id)) return;
            cancelled.add(id);
            s = Objects.equals(id, currentId) ? currentStatement : null;
        }
        if (s == null) return;
        // Runs separately so that the next request, or the end, can be read even if the cancellation is stuck on the network.
        Thread.ofVirtual().start(() -> {
            try {
                s.cancel();
            } catch (SQLException | RuntimeException e) {
                System.err.println("db-mcp-worker: could not request the cancellation: " + e.getClass().getSimpleName());
            }
        });
    }

    Map<String, Object> handle(Map<String, Object> request) throws Failure {
        Object id = request.get("id");
        synchronized (lock) { currentId = id; }
        try {
            checkCancelled();
            return switch (String.valueOf(request.get("type"))) {
                case "hello" -> hello(request);
                case "configure" -> configure(request);
                case "query" -> query(request);
                case "prepare" -> prepare(request);
                case "metadata" -> metadata(request);
                case "check" -> check();
                case "change" -> change(request);
                case "checkWrite" -> checkWrite();
                case "writeTest" -> writeTest(request);
                default -> throw new Failure("DRIVER_FAILED", "Unknown request: " + request.get("type"));
            };
        } finally {
            synchronized (lock) {
                currentId = null;
                currentStatement = null;
                cancelled.remove(id);
                pending.remove(id);
            }
        }
    }

    private Map<String, Object> hello(Map<String, Object> m) throws Failure {
        if (!Objects.equals(m.get("protocol"), Frames.PROTOCOL))
            throw new Failure("DRIVER_FAILED", "The protocol versions differ. Reinstall DB MCP");
        if (driver != null) throw new Failure("DRIVER_FAILED", "The driver is already loaded");
        List<URL> jars = new ArrayList<>();
        try {
            for (Object o : (List<?>) m.get("jars")) {
                Map<?, ?> jar = (Map<?, ?>) o;
                Path path = Path.of((String) jar.get("path"));
                if (!Files.isRegularFile(path)) throw new Failure("DRIVER_NOT_INSTALLED", "The jar is missing: " + path.getFileName());
                if (!sha256(path).equalsIgnoreCase((String) jar.get("sha256")))
                    throw new Failure("DRIVER_FAILED", "The jar is not the same as when it was registered: " + path.getFileName());
                jars.add(path.toUri().toURL());
            }
            // Only the jars and the Java standard library are visible, so that they do not clash with DB MCP's own libraries.
            URLClassLoader loader = new URLClassLoader(jars.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
            Thread.currentThread().setContextClassLoader(loader);
            driver = (Driver) loader.loadClass((String) m.get("driverClass")).getDeclaredConstructor().newInstance();
        } catch (Failure e) {
            throw e;
        } catch (IOException | ReflectiveOperationException | ClassCastException | LinkageError e) {
            throw new Failure("DRIVER_FAILED", "The driver could not be loaded: " + e);
        }
        profile = Profile.of((String) m.get("profile"));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("protocol", Frames.PROTOCOL);
        r.put("driverVersion", driver.getMajorVersion() + "." + driver.getMinorVersion());
        return r;
    }

    private Map<String, Object> configure(Map<String, Object> m) throws Failure {
        if (driver == null || url != null) throw new Failure("DRIVER_FAILED", "configure was called out of order");
        url = (String) m.get("url");
        profile.accept(url);
        properties.putAll(profile.defaults());
        if (m.get("properties") instanceof Map<?, ?> extra)
            extra.forEach((k, v) -> properties.setProperty(k.toString(), v.toString()));
        if (m.get("user") instanceof String user && !user.isEmpty()) properties.setProperty("user", user);
        if (m.get("password") instanceof String p) {
            password = p;
            properties.setProperty("password", p);
        }
        // Must come after the overrides from [properties].
        Map<String, String> fixed = "write".equals(m.get("use")) ? profile.writeProperties() : profile.readOnlyProperties();
        properties.stringPropertyNames().stream().filter(k -> fixed.keySet().stream().anyMatch(k::equalsIgnoreCase)).forEach(properties::remove);
        properties.putAll(fixed);
        try {
            if (!driver.acceptsURL(url)) throw new Failure("CONNECTION_FAILED", "This driver cannot use this connection URL");
        } catch (SQLException e) {
            throw new Failure("CONNECTION_FAILED", hideSecrets(e.getMessage()));
        }
        return Map.of();
    }

    /** Opens a connection. extra holds settings for this time only. */
    private Connection open(Map<String, String> extra) throws Failure {
        if (url == null) throw new Failure("DRIVER_FAILED", "The connection settings have not arrived");
        Properties p = new Properties();
        p.putAll(properties);
        p.putAll(extra);
        try {
            Connection c = driver.connect(url, p);
            if (c == null) throw new Failure("CONNECTION_FAILED", "This driver cannot use this connection URL");
            return c;
        } catch (SQLException e) {
            throw new Failure("CONNECTION_FAILED", hideSecrets(message(e)) + profile.hint(e), e.getSQLState(), e.getErrorCode());
        }
    }

    interface Work<T> { T run(Connection c) throws SQLException, Failure; }

    /** Runs the work in a read-only transaction, and always rolls back and closes. */
    private <T> T readOnly(Map<String, String> extra, Work<T> work) throws Failure {
        Connection c = open(extra);
        try {
            profile.beginReadOnly(c);
            checkCancelled();
            return work.run(c);
        } catch (SQLException e) {
            throw sqlFailure(e);
        } finally {
            closeQuietly(c);
        }
    }

    Failure sqlFailure(SQLException e) {
        synchronized (lock) {
            if (cancelled.contains(currentId)) return new Failure("CANCELLED", "Cancelled", e.getSQLState(), e.getErrorCode());
        }
        return new Failure("SQL_ERROR", hideSecrets(message(e)), e.getSQLState(), e.getErrorCode());
    }

    void checkCancelled() throws Failure {
        synchronized (lock) {
            if (cancelled.contains(currentId)) throw new Failure("CANCELLED", "Cancelled");
        }
    }

    /** Once the commit starts, requests to cancel are no longer accepted. */
    void beforeCommit() throws Failure {
        synchronized (lock) {
            checkCancelled();
            currentStatement = null;
        }
    }

    void running(Statement s) throws Failure {
        synchronized (lock) { currentStatement = s; }
        checkCancelled();
    }

    private Map<String, Object> query(Map<String, Object> m) throws Failure {
        int maxRows = (Integer) m.get("maxRows");
        int maxBytes = Math.min((Integer) m.get("maxBytes"), Frames.MAX_BYTES - 256 * 1024);
        int maxValueChars = (Integer) m.get("maxValueChars");
        List<?> parameters = m.get("parameters") instanceof List<?> l ? l : List.of();
        return readOnly(Map.of(), c -> {
            try (PreparedStatement s = c.prepareStatement((String) m.get("sql"))) {
                running(s);
                s.setMaxRows(maxRows + 1);
                profile.stream(s);
                Values.bind(s, parameters, profile.typedByValue());
                Map<String, Object> r;
                if (s.execute()) {
                    try (ResultSet rs = s.getResultSet()) {
                        r = Values.read(rs, maxRows, maxBytes, maxValueChars, profile.typedByValue());
                    }
                } else {
                    throw new Failure("SQL_ERROR", "The SQL did not return a result set. Any changes were rolled back");
                }
                r.put("warnings", profile.warnings(c, s).stream().limit(10).map(w -> Values.cut(hideSecrets(w), 500)).toList());
                return r;
            }
        });
    }

    /** Makes the database only prepare the SQL, to find wrong column names and syntax errors. Does not run it. */
    private Map<String, Object> prepare(Map<String, Object> m) throws Failure {
        return readOnly(profile.prepareProperties(), c -> {
            try (PreparedStatement s = c.prepareStatement((String) m.get("sql"))) {
                running(s);
                Map<String, Object> r = new LinkedHashMap<>();
                var columns = s.getMetaData();
                r.put("columnCount", columns == null ? 0 : columns.getColumnCount());
                try {
                    r.put("parameterCount", s.getParameterMetaData().getParameterCount());
                } catch (SQLException e) {
                    // Some drivers cannot return information about the parameters. Mistakes in the SQL are found above.
                    r.put("parameterCount", null);
                }
                return r;
            }
        });
    }

    private Map<String, Object> metadata(Map<String, Object> m) throws Failure {
        return readOnly(Map.of(), c -> new Metadata(c, profile).answer(m));
    }

    private Map<String, Object> check() throws Failure {
        return readOnly(Map.of(), c -> {
            var d = c.getMetaData();
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("product", d.getDatabaseProductName());
            r.put("productVersion", d.getDatabaseProductVersion());
            r.put("driver", d.getDriverName());
            r.put("driverVersion", d.getDriverVersion());
            String quote = d.getIdentifierQuoteString();
            r.put("identifierQuote", quote == null || quote.isBlank() ? null : quote);
            r.put("unquotedIdentifiers", d.storesLowerCaseIdentifiers() ? "lower" : d.storesUpperCaseIdentifiers() ? "upper" : "asWritten");
            r.put("readOnlyTransaction", profile.verifiesReadOnly() ? "verified" : "requested");
            r.putAll(profile.checkAccount(c));
            return r;
        });
    }

    private Map<String, Object> change(Map<String, Object> m) throws Failure {
        Connection c = open(Map.of());
        try {
            return new Change(this, profile, c, m).run();
        } catch (SQLException e) {
            throw sqlFailure(e);
        } finally {
            closeQuietly(c);
        }
    }

    /** Connects with the write account and checks what can be rolled back. Changes nothing. */
    private Map<String, Object> checkWrite() throws Failure {
        Connection c = open(Map.of());
        try {
            c.setAutoCommit(false);
            profile.beginWrite(c);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("reversible", profile.reversible(c).toMessage());
            r.put("findings", profile.checkWriteAccount(c));
            return r;
        } catch (SQLException e) {
            throw sqlFailure(e);
        } finally {
            closeQuietly(c);
        }
    }

    private static void closeQuietly(Connection c) {
        try {
            if (!c.getAutoCommit()) c.rollback();
        } catch (SQLException | RuntimeException ignored) {
            // If the connection is gone, the database rolls back by itself.
        }
        try {
            c.close();
        } catch (SQLException | RuntimeException ignored) {
            // A failure to close does not change the result.
        }
    }

    /** Used only by doctor --write-test. Touches nothing but its temporary table. */
    private Map<String, Object> writeTest(Map<String, Object> m) throws Failure {
        String table = (String) m.get("table");
        if (table == null || !table.matches("db_mcp_test_[a-z0-9]{8}")) throw new Failure("DRIVER_FAILED", "Wrong name for the test table");
        try (Connection c = open(Map.of())) {
            return WriteTest.run(c, String.valueOf(m.get("step")), table);
        } catch (SQLException e) {
            throw sqlFailure(e);
        }
    }

    private static String message(SQLException e) {
        String text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().strip();
        // When a connection fails, the real reason is sometimes only in the cause.
        for (Throwable t = e.getCause(); t != null; t = t.getCause())
            if (t.getMessage() != null && !text.contains(t.getMessage())) text += " / " + t.getMessage().strip();
        return Values.cut(text, 4000);
    }

    String hideSecrets(String text) {
        if (text == null) return "";
        if (password.length() >= 3) text = text.replace(password, "***");
        if (url != null) text = text.replace(url, "(connection URL)");
        return text;
    }

    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            new DigestInputStream(in, digest).transferTo(java.io.OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
