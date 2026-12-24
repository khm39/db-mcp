package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.Approvals.WriteTest;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.config.Environment;
import com.kuraft.dbmcp.core.config.Permission;
import com.kuraft.dbmcp.core.sql.SqlKind;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import com.kuraft.dbmcp.core.secret.Key;
import com.kuraft.dbmcp.core.secret.Secrets;
import com.kuraft.dbmcp.core.service.Service;
import com.kuraft.dbmcp.core.worker.WorkerPool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** db-mcp doctor … */
final class Doctor {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final ConfigStore store;
    private final Home home;
    private final Path workerJar;
    private final Consumer<String> out;

    Doctor(ConfigStore store, Path workerJar, Consumer<String> out) {
        this.store = store;
        this.home = store.home();
        this.workerJar = workerJar;
        this.out = out;
    }

    /** UNKNOWN means that the list of permissions does not tell and --write-test has not been run either. */
    enum Account { READ_ONLY, UNVERIFIED, UNKNOWN, FAILED }

    /** Creates no table and writes nothing. */
    Account check(String name) {
        store.settings().problems().forEach(p -> out.accept("✗ settings.toml: " + p));
        try {
            Entry e = store.connection(name);
            out.accept("✓ Read the settings file (" + e.config().environment().label + ", driver " + e.config().driver() + ")");
            Key key = Key.load(store.settings().keyFile());
            if (!SecureFiles.isPrivate(home.root())) out.accept("! Others can read " + home.display(home.root()) + ". Restrict its permissions to yourself");
            new Approvals(home).check(key, e);
            out.accept("✓ The settings are approved");
            try (WorkerPool pool = pool()) {
                Map<String, Object> r = pool.use(e, Use.READ, w -> w.call(Map.of("type", "check"), LIMIT));
                out.accept("✓ Connected: " + r.get("product") + " " + first(r.get("productVersion")) + " / " + r.get("driver") + " " + first(r.get("driverVersion")));
                out.accept("verified".equals(r.get("readOnlyTransaction")) ? "✓ Verified that transactions are read-only"
                        : "- For this product, DB MCP cannot verify that transactions are read-only");
                Object readOnly = r.get("accountReadOnly");
                List<?> findings = r.get("findings") instanceof List<?> f ? f : List.of();
                WriteTest t = new Approvals(home).writeTest(key, e);
                if (!writing(pool, e, t)) return Account.FAILED;
                if (Boolean.TRUE.equals(readOnly)) {
                    out.accept(findings.isEmpty() ? "✓ The read account has no permission to write" : "✓ Verified that it cannot write. " + findings.getFirst());
                    return Account.READ_ONLY;
                }
                if (readOnly == null && t != null && t.readRefused()) {
                    out.accept("✓ --write-test has verified that the read account cannot write");
                    return Account.READ_ONLY;
                }
                out.accept("! Could not verify that the read account cannot write");
                findings.forEach(x -> out.accept("    " + x.toString().replace("<name>", name)));
                out.accept(e.config().read().allowUnverified() ? "  allow_unverified = true, so DB MCP reads without confirmation"
                        : "  You can use it as it is, but the confirmation form appears for every read");
                return readOnly == null && t == null ? Account.UNKNOWN : Account.UNVERIFIED;
            }
        } catch (DbmcpException x) {
            out.accept("✗ " + Service.describe(x).replaceFirst("\n.*", ""));
            if (x.command != null) out.accept("  This command can fix it: " + x.command);
            return Account.FAILED;
        } catch (IOException x) {
            out.accept("✗ " + x.getMessage());
            return Account.FAILED;
        }
    }

    /** Tries to connect with the write account. False if that fails. */
    private boolean writing(WorkerPool pool, Entry e, WriteTest t) {
        boolean allowed = e.config().permissions().entrySet().stream().anyMatch(p -> p.getKey() != SqlKind.READ && p.getValue() != Permission.DENY);
        if (e.config().write() == null) {
            if (allowed) out.accept("! Writing is allowed, but there is no write account, so DB MCP cannot write. Register one with db-mcp connection write " + e.name());
            return true;
        }
        try {
            Map<String, Object> r = pool.use(e, Use.WRITE, w -> w.call(Map.of("type", "checkWrite"), LIMIT));
            out.accept("✓ Connected with the write account" + (allowed ? "" : ". However, the permissions in the settings forbid writing"));
            Map<?, ?> can = (Map<?, ?>) r.get("reversible");
            Object data = can.get("data") == null ? t == null ? null : (Object) t.rollbackWorks() : can.get("data");
            out.accept(Boolean.TRUE.equals(data) ? "✓ Data changes can be rolled back if the row count does not match"
                    : data == null ? "- It is not known whether data changes can be rolled back. Check with db-mcp doctor " + e.name() + " --write-test (development and staging only). Until then, they are treated as risky changes"
                    : "! Data changes cannot be rolled back, so they are treated as risky changes");
            if (!Boolean.TRUE.equals(can.get("schema"))) out.accept("- Schema changes cannot be rolled back in this product");
            if (r.get("findings") instanceof List<?> f) f.forEach(x -> out.accept("! Write account: " + x));
            if (e.config().environment() == Environment.PRODUCTION) out.accept("! A production connection has a write account. DB MCP cannot fully prevent this account from being used without going through DB MCP");
            return true;
        } catch (DbmcpException x) {
            out.accept("✗ Write account: " + Service.describe(x).replaceFirst("\n.*", ""));
            if (x.command != null) out.accept("  This command can fix it: " + x.command);
            return false;
        }
    }

    private static String first(Object text) { return String.valueOf(text).lines().findFirst().orElse(""); }

    private WorkerPool pool() { return new WorkerPool(home, workerJar, new Secrets(store), LIMIT); }

    /** Creates a temporary table and tests refused writes, rollbacks and checks that only prepare the SQL. */
    boolean writeTest(String name, Terminal t) throws DbmcpException, IOException {
        Entry e = store.connection(name);
        Key key = Key.load(store.settings().keyFile());
        Approvals approvals = new Approvals(home);
        approvals.check(key, e);
        if (e.config().environment() == Environment.PRODUCTION) throw new Stop("The environment is production, so --write-test does not run");
        if (e.config().write() == null)
            throw new Stop("--write-test needs an account that can create tables.\nEither add [write] to " + home.display(home.connectionConfig(name)) + " and run db-mcp connection review " + name + ", or register it with db-mcp connection write " + name);
        byte[] random = new byte[4];
        new SecureRandom().nextBytes(random);
        String table = "db_mcp_test_" + java.util.HexFormat.of().formatHex(random);
        if (!t.confirm("Create a temporary table " + table + " on connection " + name + " (" + e.config().environment().label + ") and drop it after the test?", false)) throw new Stop("Stopped");

        try (WorkerPool pool = pool()) {
            step(pool, e, Use.WRITE, "create", table);
            boolean readRefused, rollback, prepare;
            try {
                Map<String, Object> refused = step(pool, e, Use.READ, "refused", table);
                Object writable = step(pool, e, Use.READ, "privileges", table).get("writable");
                List<String> passed = List.of("insert", "update", "delete", "create").stream().filter(k -> refused.get(k) == null).toList();
                boolean others = writable instanceof List<?> l && !l.isEmpty();
                readRefused = passed.isEmpty() && !others;
                out.accept(readRefused ? "✓ All writes with the read account were refused"
                        : !passed.isEmpty() ? "! The read account was able to write: " + String.join(", ", passed) : "! The read account can write to some tables: " + writable);
                if (readRefused && writable == null) out.accept("  For this product, DB MCP could not check the permissions on other tables");
                rollback = Integer.valueOf(1).equals(step(pool, e, Use.WRITE, "rollback", table).get("rows"));
                // If the read account was able to write, the count has changed and cannot be compared with the earlier one without creating the table again.
                out.accept(rollback ? "✓ A write was rolled back" : passed.isEmpty() ? "! A write remained after it was rolled back" : "- Rollback could not be tested");
                Map<String, Object> p = step(pool, e, Use.WRITE, "prepare", table);
                prepare = rollback && Integer.valueOf(1).equals(p.get("rows")) && p.get("badColumn") != null;
                out.accept(prepare ? "✓ Preparing the SQL did not run it, and found a wrong column name" : "- The check before running is not used on this connection");
            } finally {
                try {
                    step(pool, e, Use.WRITE, "drop", table);
                    out.accept("✓ Dropped the temporary table");
                } catch (DbmcpException x) {
                    out.accept("✗ The temporary table " + table + " could not be dropped. Drop it by hand: " + x.getMessage());
                }
            }
            approvals.saveWriteTest(key, e, new WriteTest(readRefused, rollback, prepare));
            return readRefused;
        }
    }

    private static Map<String, Object> step(WorkerPool pool, Entry e, Use use, String step, String table) throws DbmcpException {
        return pool.use(e, use, w -> w.call(Map.of("type", "writeTest", "step", step, "table", table), LIMIT));
    }
}
