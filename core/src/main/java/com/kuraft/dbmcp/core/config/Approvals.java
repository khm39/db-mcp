package com.kuraft.dbmcp.core.config;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.secret.Key;
import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** 人が承認した設定の印と、doctor --write-test の結果。鍵がないと作れない。 */
public final class Approvals {
    private static final TypeReference<TreeMap<String, Map<String, Object>>> TYPE = new TypeReference<>() {};

    public record WriteTest(boolean readRefused, boolean rollbackWorks, boolean prepareSafe) {}

    private final Home home;

    public Approvals(Home home) { this.home = home; }

    /** 設定の中身を表す文字列。同じ設定なら、いつも同じになる。 */
    public static String fingerprint(Entry e) { return Frames.JSON.writeValueAsString(sorted(e.config().canonical(e.driver()))); }

    public void check(Key key, Entry e) throws DbmcpException {
        Map<String, Object> saved = read("approvals.json").get(e.name());
        String now = fingerprint(e);
        if (saved == null) throw changed(e, "接続先 " + e.name() + " の設定は、まだ承認されていません");
        if (!same(key.mac("approval", now), saved.get("mac"))) throw changed(e, "接続先 " + e.name() + " の設定が、承認した内容から変わっています");
    }

    public void approve(Key key, Entry e) throws IOException {
        String now = fingerprint(e);
        put("approvals.json", e.name(), Map.of("mac", key.mac("approval", now), "approved", now));
    }

    /** 承認した内容との違い。前の内容が信用できなければ、今の内容を全部並べる。 */
    public List<String> differences(Key key, Entry e) {
        Map<String, Object> saved = read("approvals.json").get(e.name());
        Map<String, String> before = new TreeMap<>(), now = new TreeMap<>();
        flatten("", Frames.JSON.readValue(fingerprint(e), new TypeReference<Map<String, Object>>() {}), now);
        if (saved != null && saved.get("approved") instanceof String old && same(key.mac("approval", old), saved.get("mac")))
            flatten("", Frames.JSON.readValue(old, new TypeReference<Map<String, Object>>() {}), before);
        TreeSet<String> names = new TreeSet<>(before.keySet());
        names.addAll(now.keySet());
        List<String> r = new ArrayList<>();
        for (String n : names) {
            String a = before.get(n), b = now.get(n);
            if (a == null) r.add("+ " + n + " = " + b);
            else if (b == null) r.add("- " + n + " = " + a);
            else if (!a.equals(b)) r.add("  " + n + ": " + a + " → " + b);
        }
        return r;
    }

    private static void flatten(String prefix, Map<?, ?> m, Map<String, String> to) {
        m.forEach((k, v) -> {
            if (v instanceof Map<?, ?> inner) flatten(prefix + k + ".", inner, to);
            else to.put(prefix + k, String.valueOf(v));
        });
    }

    public void saveWriteTest(Key key, Entry e, WriteTest t) throws IOException {
        put("write-tests.json", e.name(), Map.of("readRefused", t.readRefused, "rollbackWorks", t.rollbackWorks, "prepareSafe", t.prepareSafe,
                "mac", key.mac("write-test", tested(e, t))));
    }

    /** URL、アカウント、jarのどれかが変わっていれば、前の試験は使えないので null。 */
    public WriteTest writeTest(Key key, Entry e) {
        Map<String, Object> m = read("write-tests.json").get(e.name());
        if (m == null) return null;
        WriteTest t = new WriteTest(Boolean.TRUE.equals(m.get("readRefused")), Boolean.TRUE.equals(m.get("rollbackWorks")), Boolean.TRUE.equals(m.get("prepareSafe")));
        return same(key.mac("write-test", tested(e, t)), m.get("mac")) ? t : null;
    }

    private static String tested(Entry e, WriteTest t) {
        ConnectionConfig c = e.config();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", c.name());
        m.put("url", c.url());
        m.put("properties", new TreeMap<>(c.properties()));
        m.put("read", c.account(Use.READ).user());
        m.put("write", c.write() == null ? null : c.write().user());
        m.put("driver", sorted(e.driver().canonical()));
        m.put("result", List.of(t.readRefused, t.rollbackWorks, t.prepareSafe));
        return Frames.JSON.writeValueAsString(m);
    }

    public void remove(String name) throws IOException {
        put("approvals.json", name, null);
        put("write-tests.json", name, null);
    }

    private void put(String file, String name, Map<String, Object> value) throws IOException {
        SecureFiles.locked(home.state().resolve("lock"), () -> {
            TreeMap<String, Map<String, Object>> m = read(file);
            if (value == null) m.remove(name);
            else m.put(name, value);
            SecureFiles.write(home.state().resolve(file), Frames.JSON.writeValueAsString(m) + "\n");
            return null;
        });
    }

    /** 読めなければ、承認も試験もなかったものとして扱う。 */
    private TreeMap<String, Map<String, Object>> read(String file) {
        Path p = home.state().resolve(file);
        try {
            return Files.exists(p) ? Frames.JSON.readValue(Files.readString(p), TYPE) : new TreeMap<>();
        } catch (IOException | JacksonException e) {
            return new TreeMap<>();
        }
    }

    private static Object sorted(Object o) {
        if (!(o instanceof Map<?, ?> m)) return o;
        TreeMap<String, Object> r = new TreeMap<>();
        m.forEach((k, v) -> r.put(k.toString(), sorted(v)));
        return r;
    }

    private static boolean same(String a, Object b) {
        return b instanceof String s && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), s.getBytes(StandardCharsets.UTF_8));
    }

    private static DbmcpException changed(Entry e, String why) {
        return new DbmcpException(ErrorCode.CONFIG_CHANGED, why, "db-mcp connection approve " + e.name());
    }
}
