package dbmcp.core.worker;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;

/** dev/testdb.sh で始めた使い捨てDBへの接続。動いていなければ、その試験は飛ばす。 */
public enum TestDb {
    PG("pg.jar", "org.postgresql.Driver", "postgresql", "jdbc:postgresql://127.0.0.1:55432/shop", 55432),
    MY("my.jar", "com.mysql.cj.jdbc.Driver", "mysql", "jdbc:mysql://127.0.0.1:53306/shop?allowPublicKeyRetrieval=true&useSSL=false", 53306),
    H2("h2.jar", "org.h2.Driver", "generic", null, 0);

    public final String jar, driverClass, profile, url;
    private final int port;

    TestDb(String jar, String driverClass, String profile, String url, int port) {
        this.jar = jar;
        this.driverClass = driverClass;
        this.profile = profile;
        this.url = url;
        this.port = port;
    }

    public static Path projectRoot() {
        Path p = Path.of("").toAbsolutePath();
        return Files.isDirectory(p.resolve("dev")) ? p : p.getParent();
    }

    public Path jarPath() { return projectRoot().resolve("dev/jars").resolve(jar); }

    public static Path workerJar() { return projectRoot().resolve("worker/target/dbmcp-worker.jar"); }

    public static String sha256(Path p) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public void assumeRunning() {
        Assumptions.assumeTrue(Files.exists(jarPath()), "dev/jars に " + jar + " がない");
        if (port == 0) return;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 500);
        } catch (IOException e) {
            Assumptions.abort("dev/testdb.sh start を先に実行する");
        }
    }

    public Map<String, Object> hello() {
        return Map.of("type", "hello", "protocol", 1, "profile", profile, "driverClass", driverClass,
                "jars", List.of(Map.of("path", jarPath().toString(), "sha256", sha256(jarPath()))));
    }

    public WorkerProcess start(String url, String user, String password) throws Exception {
        assumeRunning();
        return new WorkerProcess(workerJar(), hello(),
                Map.of("type", "configure", "url", url, "user", user, "password", password), Duration.ofSeconds(2));
    }

    public WorkerProcess start(String user) throws Exception {
        return start(url, user, user.equals("rw") ? "rw-secret-pw" : "ro-secret-pw");
    }
}
