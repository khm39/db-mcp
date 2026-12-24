package com.kuraft.dbmcp.core.config;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.secret.Key;
import com.kuraft.dbmcp.core.secret.Secrets;
import com.kuraft.dbmcp.core.secret.Vault;
import com.kuraft.dbmcp.core.sql.SqlKind;
import com.kuraft.dbmcp.core.worker.TestDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigTest {
    static final String BASE = "name = \"a\"\nenvironment = \"development\"\ndriver = \"h2\"\nurl = \"jdbc:h2:mem:a\"\n";

    @TempDir Path dir;
    TestHome t;

    @BeforeEach void start() throws Exception {
        t = new TestHome(dir.resolve("home"));
        t.driver(TestDb.H2, "h2");
    }

    ErrorCode code(org.junit.jupiter.api.function.Executable x) { return assertThrows(DbmcpException.class, x).code; }

    @Test void defaultsAreSafe() throws Exception {
        t.toml("a", BASE + "[read]\nuser = \"sa\"\n");
        ConnectionConfig c = t.store.connection("a").config();
        assertEquals(Permission.ALLOW, c.permissions().get(SqlKind.READ));
        for (SqlKind k : List.of(SqlKind.CHANGE, SqlKind.RISKY_CHANGE, SqlKind.SCHEMA)) assertEquals(Permission.DENY, c.permissions().get(k));
        assertFalse(c.read().allowUnverified());
        assertEquals(Limits.DEFAULT, c.limits());
    }

    @Test void mistakesDisableOnlyThatConnection() throws Exception {
        t.toml("a", BASE + "[read]\nuser = \"sa\"\n");
        String[] bad = {
            "typo = 1\n[read]\n", "[read]\nallow_unverifed = true\n", "[read]\n[permissions]\nread = \"yes\"\n", "[read]\n[permissions]\nraed = \"deny\"\n",
            "[read]\n[limits]\nmax_rows = 5000\n", "", "[read]\n[properties]\npassword = \"x\"\n", "[read]\n[properties]\ntrustStorePassword = \"x\"\n",
            "[read]\n[properties]\nuser = \"x\"\n", "[read]\nsecret = \"command\"\n", "[read]\nsecret = \"plain\"\n", "[read\n", "[read]\nsecret_command = [\"x\"]\n"};
        for (String b : bad) {
            t.toml("b", BASE.replace("\"a\"", "\"b\"") + b);
            assertEquals(ErrorCode.CONNECTION_DISABLED, code(() -> t.store.connection("b")), b);
            assertTrue(t.store.connections().get("a").usable());
            assertFalse(t.store.connections().get("b").usable());
        }
        for (String url : List.of("jdbc:postgresql://h/d?user=u&password=p", "jdbc:postgresql://u:p@h/d", "jdbc:sqlserver://h;password=p", "jdbc:oracle:thin:scott/tiger@h:1521/x",
                "jdbc:mysql://u@h/d", "jdbc:mysql://address=(host=h)(password=p)/d", "http://x", "jdbc:sqlserver://h;user=u")) {
            t.toml("b", BASE.replace("\"a\"", "\"b\"").replace("jdbc:h2:mem:a", url) + "[read]\n");
            assertEquals(ErrorCode.CONNECTION_DISABLED, code(() -> t.store.connection("b")), url);
        }
        for (String url : List.of("jdbc:postgresql://h:5432/d?ssl=true", "jdbc:oracle:thin:@//h:1521/x", "jdbc:sqlserver://h:1433;databaseName=d;encrypt=true",
                "jdbc:mysql://h:3306/d?allowPublicKeyRetrieval=true", "jdbc:h2:/tmp/x;AUTO_SERVER=TRUE", "jdbc:sqlite:C:/a/b.db"))
            assertEquals(List.of(), ConnectionConfig.urlProblems(url), url);
        assertEquals(ErrorCode.UNKNOWN_CONNECTION, code(() -> t.store.connection("../a")));
        t.toml("c", BASE.replace("\"a\"", "\"c\"").replace("\"h2\"", "\"nothing\"") + "[read]\n");
        assertEquals(ErrorCode.DRIVER_NOT_INSTALLED, code(() -> t.store.connection("c")));
    }

    @Test void approvalStopsChangedSettings() throws Exception {
        Approvals approvals = new Approvals(t.home);
        t.toml("a", BASE + "[read]\nuser = \"sa\"\n");
        Entry first = t.store.connection("a");
        assertEquals(ErrorCode.CONFIG_CHANGED, code(() -> approvals.check(t.key, first)));
        approvals.approve(t.key, first);
        approvals.check(t.key, t.store.connection("a"));
        // Differences in notation alone count as the same settings
        t.toml("a", "# a note\n" + BASE + "\n[read]\nuser = 'sa'\n");
        approvals.check(t.key, t.store.connection("a"));
        for (String changed : List.of(BASE.replace("mem:a", "mem:b") + "[read]\nuser = \"sa\"\n", BASE + "[read]\nuser = \"x\"\n",
                BASE + "[read]\nuser = \"sa\"\nallow_unverified = true\n", BASE + "[read]\nuser = \"sa\"\n[permissions]\nchange = \"allow\"\n",
                BASE + "[read]\nuser = \"sa\"\n[limits]\nmax_rows = 1000\n", BASE + "[read]\nuser = \"sa\"\n[properties]\nx = \"y\"\n")) {
            t.toml("a", changed);
            assertEquals(ErrorCode.CONFIG_CHANGED, code(() -> approvals.check(t.key, t.store.connection("a"))), changed);
        }
        t.toml("a", BASE + "[read]\nuser = \"sa\"\n[permissions]\nchange = \"allow\"\n");
        assertEquals(List.of("  permissions.change: deny → allow"), approvals.differences(t.key, t.store.connection("a")));
        // A mark made with another key does not count
        Key other = Key.loadOrCreate(dir.resolve("other"));
        approvals.approve(other, t.store.connection("a"));
        assertEquals(ErrorCode.CONFIG_CHANGED, code(() -> approvals.check(t.key, t.store.connection("a"))));
        // It also stops if the content of the driver changes
        approvals.approve(t.key, t.store.connection("a"));
        t.driver(TestDb.PG, "h2");
        assertEquals(ErrorCode.CONFIG_CHANGED, code(() -> approvals.check(t.key, t.store.connection("a"))));
    }

    @Test void writeTestResultIsBoundToTheConnection() throws Exception {
        Approvals approvals = new Approvals(t.home);
        t.toml("a", BASE + "[read]\nuser = \"sa\"\n");
        approvals.saveWriteTest(t.key, t.store.connection("a"), new Approvals.WriteTest(true, true, false));
        assertEquals(new Approvals.WriteTest(true, true, false), approvals.writeTest(t.key, t.store.connection("a")));
        Path file = t.home.state().resolve("write-tests.json");
        String saved = Files.readString(file);
        Files.writeString(file, saved.replace("\"prepareSafe\":false", "\"prepareSafe\":true"));
        assertNull(approvals.writeTest(t.key, t.store.connection("a")));
        Files.writeString(file, saved);
        t.toml("a", BASE + "[read]\nuser = \"other\"\n");
        assertNull(approvals.writeTest(t.key, t.store.connection("a")));
    }

    @Test void vaultIsBoundToTheUrlAndUser() throws Exception {
        Vault vault = new Vault(t.home);
        t.toml("a", BASE + "[read]\nuser = \"sa\"\n[write]\nuser = \"sa\"\n");
        ConnectionConfig c = t.store.connection("a").config();
        vault.put(t.key, c, Use.READ, "ひみつpass".toCharArray());
        assertEquals("ひみつpass", vault.get(t.key, c, Use.READ));
        assertFalse(Files.readString(t.home.vault()).contains("pass"));
        assertEquals(ErrorCode.SECRET_UNAVAILABLE, code(() -> vault.get(t.key, c, Use.WRITE)));
        Files.writeString(t.home.vault(), Files.readString(t.home.vault()).replace("a/read", "a/write"));
        assertEquals(ErrorCode.SECRET_UNAVAILABLE, code(() -> vault.get(t.key, c, Use.WRITE)), "swapping the purpose");
        vault.put(t.key, c, Use.READ, "x".toCharArray());
        for (String changed : List.of(BASE.replace("mem:a", "mem:evil") + "[read]\nuser = \"sa\"\n", BASE + "[read]\nuser = \"sb\"\n")) {
            t.toml("a", changed);
            assertEquals(ErrorCode.SECRET_UNAVAILABLE, code(() -> vault.get(t.key, t.store.connection("a").config(), Use.READ)));
        }
        vault.remove("a");
        assertEquals("{}", Files.readString(t.home.vault()).strip());
    }

    @Test void keyMustBePrivate() throws Exception {
        Path key = t.home.secrets().resolve("key");
        assertTrue(SecureFiles.isPrivate(key));
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(ErrorCode.SECRET_UNAVAILABLE, code(() -> Key.load(key)));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(t.home.root())));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(t.home.driverConfig("h2"))));
    }

    @Test void secretCommand() throws Exception {
        Secrets secrets = new Secrets(t.store);
        t.toml("a", BASE + "[read]\nsecret = \"command\"\nsecret_command = [\"printf\", \"from-command\\nmore\"]\n");
        assertEquals("from-command", secrets.password(t.store.connection("a").config(), Use.READ));
        t.toml("a", BASE + "[read]\nsecret = \"command\"\nsecret_command = [\"false\"]\n");
        assertEquals(ErrorCode.SECRET_UNAVAILABLE, code(() -> secrets.password(t.store.connection("a").config(), Use.READ)));
    }

    @Test void writtenTomlReadsBack() throws Exception {
        t.toml("a", BASE + "[read]\nuser = \"s\\\"a\\\\\"\nsecret = \"command\"\nsecret_command = [\"op\", \"read x\"]\n[write]\nuser = \"w\"\n[permissions]\nread = \"ask\"\n[properties]\n\"a.b\" = \"c\"\n");
        Entry e = t.store.connection("a");
        t.toml("a", e.config().toToml());
        assertEquals(Approvals.fingerprint(e), Approvals.fingerprint(t.store.connection("a")));
    }

    @Test void settingsFile() throws Exception {
        SecureFiles.write(t.home.settings(), "[limits]\nmax_rows = 50\n[log]\nkeep_days = 7\n");
        t.toml("a", BASE + "[read]\n");
        assertEquals(50, t.store.connection("a").config().limits().maxRows());
        assertEquals(7, t.store.settings().logKeepDays());
        SecureFiles.write(t.home.settings(), "[limits]\nmax_row = 50\n");
        assertEquals(ErrorCode.CONNECTION_DISABLED, code(() -> t.store.connection("a")));
    }
}
