package com.kuraft.dbmcp.core.config;

import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.secret.Key;
import com.kuraft.dbmcp.core.secret.Vault;
import com.kuraft.dbmcp.core.worker.TestDb;
import java.nio.file.Files;
import java.nio.file.Path;

/** Creates a temporary ~/.db-mcp. */
public final class TestHome {
    public final Home home;
    public final ConfigStore store;
    public final Key key;

    public TestHome(Path root) throws Exception {
        home = new Home(root);
        home.create();
        store = new ConfigStore(home);
        key = Key.loadOrCreate(home.secrets().resolve("key"));
    }

    public void driver(TestDb db, String name) throws Exception {
        String sha = TestDb.sha256(db.jarPath());
        Path dir = home.drivers().resolve(sha);
        Files.createDirectories(dir);
        String jar = db.jarPath().getFileName().toString();
        if (!Files.exists(dir.resolve(jar))) Files.copy(db.jarPath(), dir.resolve(jar));
        SecureFiles.write(home.driverConfig(name), new DriverConfig(name, db.driverClass, db.profile, "test", "none",
                java.util.List.of(new DriverConfig.Jar(jar, sha))).toToml());
    }

    public void toml(String name, String text) throws Exception { SecureFiles.write(home.connectionConfig(name), text); }

    /** Writes a connection, stores the password and approves the settings. */
    public Entry connection(String name, String driver, String url, String user, String password, String more) throws Exception {
        toml(name, "name = \"" + name + "\"\nenvironment = \"development\"\ndriver = \"" + driver + "\"\nurl = \"" + url + "\"\n[read]\nuser = \"" + user + "\"\n" + more);
        Entry e = store.connection(name);
        new Vault(home).put(key, e.config(), Use.READ, password.toCharArray());
        new Approvals(home).approve(key, e);
        return e;
    }
}
