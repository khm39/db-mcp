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

/** 設定ファイルを読む。呼ばれるたびに読み直すので、再起動なしで変更が効く。 */
public final class ConfigStore {
    private final Home home;

    /** config か problems のどちらかが入る。 */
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
        // 上限などを読めないまま動くと、人の意図より緩くなることがある。
        settings.problems().forEach(p -> problems.add("settings.toml: " + p));
        ConnectionConfig c = problems.isEmpty() ? ConnectionConfig.read(file, name, settings.limits(), problems) : null;
        DriverConfig d = c == null || c.driver().isEmpty() ? null : driver(c.driver(), problems);
        return new Entry(name, c, d, List.copyOf(problems));
    }

    private DriverConfig driver(String name, List<String> problems) {
        Path file = home.driverConfig(name);
        if (!ConnectionConfig.NAME.matcher(name).matches()) {
            problems.add("driver の名前が正しくありません");
            return null;
        }
        if (!Files.exists(file)) return null;
        List<String> own = new ArrayList<>();
        DriverConfig d = DriverConfig.read(file, name, own);
        own.forEach(p -> problems.add("ドライバ " + name + ": " + p));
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

    /** 使える接続先を返す。間違いがあれば、その理由で断る。 */
    public Entry connection(String name) throws DbmcpException {
        if (name == null || !ConnectionConfig.NAME.matcher(name).matches() || !Files.exists(home.connectionConfig(name)))
            throw new DbmcpException(ErrorCode.UNKNOWN_CONNECTION, "接続先がありません: " + name);
        Entry e = entry(home.connectionConfig(name), settings());
        if (!e.usable()) throw new DbmcpException(ErrorCode.CONNECTION_DISABLED, "接続先 " + name + " の設定に間違いがあります: " + String.join(" / ", e.problems));
        if (e.driver == null || !e.driver.installed(home))
            throw new DbmcpException(ErrorCode.DRIVER_NOT_INSTALLED, "ドライバ " + e.config.driver() + " がありません", "db-mcp driver install " + e.config.driver());
        return e;
    }

    private static List<Path> files(Path dir) {
        List<Path> r = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.toml")) {
            s.forEach(r::add);
        } catch (IOException e) {
            // フォルダがなければ、まだ何も登録されていない。
        }
        r.sort(null);
        return r;
    }

    private static String stem(Path file) {
        String n = file.getFileName().toString();
        return n.substring(0, n.length() - ".toml".length());
    }
}
