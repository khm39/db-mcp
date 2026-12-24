package com.kuraft.dbmcp.core.config;

import com.kuraft.dbmcp.core.sql.SqlKind;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** config/connections/<名前>.toml。keepChanges は、変更のパラメータと変更前の行をファイルに残すか。 */
public record ConnectionConfig(String name, Environment environment, String driver, String url, Account read, Account write,
        Map<SqlKind, Permission> permissions, Limits limits, Map<String, String> ownLimits, boolean keepChanges, Map<String, String> properties) {

    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,62}");
    private static final Pattern SECRET_NAME = Pattern.compile("(?i)password|passwd|pwd|passphrase|secret|token|credential|api_?key");
    private static final Pattern SECRET_IN_URL = Pattern.compile("(?i)(password|passwd|pwd|passphrase|secret|token|credential|api_?key)[^=&;,()?]*=|://[^/@?]*:[^/@?]*@|:thin:[^@/]*/[^@]+@");
    private static final Pattern USER_IN_URL = Pattern.compile("(?i)[?&;:,(](user|username|uid)=|://[^/?]*@");

    public enum SecretKind {
        VAULT, COMMAND, NONE;

        /** 設定ファイルと引数で使う名前。 */
        @Override public String toString() { return name().toLowerCase(java.util.Locale.ROOT); }
    }

    public record Account(String user, SecretKind secret, List<String> command, boolean allowUnverified) {
        private static Account read(Toml t, boolean read) {
            if (read) t.allow("user", "secret", "secret_command", "allow_unverified");
            else t.allow("user", "secret", "secret_command");
            SecretKind kind = t.choice("secret", SecretKind.class, SecretKind.VAULT);
            List<String> command = t.texts("secret_command");
            if ((kind == SecretKind.COMMAND) == command.isEmpty())
                t.problem("secret = \"command\" のときだけ、secret_command にコマンドと引数を並べてください");
            return new Account(t.has("user") ? t.textOrEmpty("user") : "", kind, command, read && t.bool("allow_unverified", false));
        }

        private Map<String, Object> canonical() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user", user);
            m.put("secret", secret.name());
            m.put("secret_command", command);
            m.put("allow_unverified", allowUnverified);
            return m;
        }
    }

    public enum Use {
        READ("読み取り用"), WRITE("書き込み用");

        public final String label;

        Use(String label) { this.label = label; }

        public String key() { return name().toLowerCase(java.util.Locale.ROOT); }
    }

    public Account account(Use use) { return use == Use.READ ? read : write; }

    /** 新しく登録する接続先。書いていない設定は初めの値になる。 */
    public static ConnectionConfig create(String name, Environment environment, String driver, String url, Account read, Account write, Map<SqlKind, Permission> permissions) {
        return new ConnectionConfig(name, environment, driver, url, read, write, permissions, Limits.DEFAULT, Map.of(), true, Map.of());
    }

    public ConnectionConfig withRead(Account account) {
        return new ConnectionConfig(name, environment, driver, url, account, write, permissions, limits, ownLimits, keepChanges, properties);
    }

    public ConnectionConfig withWrite(Account account, Map<SqlKind, Permission> newPermissions) {
        return new ConnectionConfig(name, environment, driver, url, read, account, newPermissions, limits, ownLimits, keepChanges, properties);
    }

    static ConnectionConfig read(Path file, String name, Limits base, List<String> problems) {
        Toml t = Toml.read(file, problems);
        if (!problems.isEmpty()) return null;
        t.allow("name", "environment", "driver", "url", "read", "write", "permissions", "limits", "log", "properties");
        if (!t.required("name").equals(name)) problems.add("name がファイル名と違います");
        if (!NAME.matcher(name).matches()) problems.add("名前に使えるのは英数字と - と _ だけです（63文字まで）");
        if (!t.has("environment")) problems.add("必要な項目がありません: environment");
        if (!t.has("read")) problems.add("必要な項目がありません: [read]");
        String url = t.required("url");
        if (!url.isEmpty() && !url.startsWith("jdbc:")) problems.add("url は jdbc: で始めてください");
        problems.addAll(urlProblems(url));
        Map<String, String> properties = t.table("properties").strings();
        for (String k : properties.keySet()) {
            if (SECRET_NAME.matcher(k).find()) problems.add("properties にパスワードらしい項目があります: " + k + "。パスワードは db-mcp connection password で保管してください");
            if (k.equalsIgnoreCase("user")) problems.add("ユーザー名は [read] か [write] の user に書いてください");
        }
        Toml p = t.table("permissions");
        Map<SqlKind, Permission> permissions = new EnumMap<>(SqlKind.class);
        p.allow("read", "change", "risky_change", "schema");
        for (SqlKind k : SqlKind.values())
            permissions.put(k, p.choice(k.key, Permission.class, k == SqlKind.READ ? Permission.ALLOW : Permission.DENY));
        Toml log = t.table("log");
        log.allow("keep_changes");
        return new ConnectionConfig(name, t.choice("environment", Environment.class, Environment.PRODUCTION), t.required("driver"), url,
                Account.read(t.table("read"), true), t.has("write") ? Account.read(t.table("write"), false) : null,
                permissions, Limits.read(t.table("limits"), base), t.table("limits").strings(), log.bool("keep_changes", true), properties);
    }

    public static List<String> urlProblems(String url) {
        if (SECRET_IN_URL.matcher(url).find())
            return List.of("接続URLにパスワードらしい項目があります。パスワードは db-mcp connection password で保管してください");
        if (USER_IN_URL.matcher(url).find()) return List.of("接続URLにユーザー名があります。[read] か [write] の user に書いてください");
        return List.of();
    }

    /** 承認の対象になる内容。書き方の違いやコメントは含まない。 */
    public Map<String, Object> canonical(DriverConfig driverConfig) {
        Map<String, Object> m = new TreeMap<>();
        m.put("name", name);
        m.put("environment", environment.key());
        m.put("url", url);
        m.put("read", read.canonical());
        if (write != null) m.put("write", write.canonical());
        Map<String, Object> p = new TreeMap<>();
        permissions.forEach((k, v) -> p.put(k.key, v.key()));
        m.put("permissions", p);
        m.put("limits", new TreeMap<>(ownLimits));
        // 初めの値のときは書かない。この項目がなかった版で承認した設定を、そのまま使えるようにするため。
        if (!keepChanges) m.put("log", Map.of("keep_changes", false));
        m.put("properties", new TreeMap<>(properties));
        m.put("driver", driver);
        m.put("driverConfig", driverConfig.canonical());
        return m;
    }

    public String toToml() {
        StringBuilder b = new StringBuilder();
        b.append("name = ").append(Toml.quote(name)).append('\n');
        b.append("environment = ").append(Toml.quote(environment.key())).append("        # development / staging / production\n");
        b.append("driver = ").append(Toml.quote(driver)).append('\n');
        b.append("url = ").append(Toml.quote(url)).append("\n\n[read]\n");
        account(b, read);
        b.append("allow_unverified = ").append(read.allowUnverified).append("    # true にすると、書き込めないと確かめられなくても確認なしで読む\n");
        if (write != null) b.append('\n').append(writeToml());
        b.append("\n[permissions]                # allow / ask / deny\n");
        permissions.forEach((k, v) -> b.append(k.key).append(" = ").append(Toml.quote(v.key())).append('\n'));
        if (!keepChanges) b.append("\n[log]\nkeep_changes = false        # 変更のパラメータと、変更前の行を残さない\n");
        if (!properties.isEmpty()) {
            b.append("\n[properties]\n");
            properties.forEach((k, v) -> b.append(Toml.quote(k)).append(" = ").append(Toml.quote(v)).append('\n'));
        }
        return b.toString();
    }

    public String writeToml() {
        StringBuilder b = new StringBuilder("[write]\n");
        account(b, write);
        return b.toString();
    }

    private static void account(StringBuilder b, Account a) {
        b.append("user = ").append(Toml.quote(a.user)).append('\n');
        b.append("secret = ").append(Toml.quote(a.secret.toString())).append("             # vault / command / none\n");
        if (!a.command.isEmpty()) b.append("secret_command = [").append(String.join(", ", a.command.stream().map(Toml::quote).toList())).append("]\n");
    }
}
