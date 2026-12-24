package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.ConnectionConfig;
import com.kuraft.dbmcp.core.config.DriverConfig;
import com.kuraft.dbmcp.core.config.DriverConfig.Jar;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import org.eclipse.aether.artifact.Artifact;

/** db-mcp driver … */
final class Drivers {
    private static final String NAME_RULE = "使えるのは英数字と - と _ です";
    private static final String CLASS_NAME = "[\\w$]+(\\.[\\w$]+)*", CLASS_RULE = "クラス名の形が違います";

    private final ConfigStore store;
    private final Home home;
    private final Terminal t;

    Drivers(ConfigStore store, Terminal t) {
        this.store = store;
        this.home = store.home();
        this.t = t;
    }

    static void list(ConfigStore store, Consumer<String> out) {
        out.accept("登録済み:");
        var installed = store.drivers();
        installed.values().forEach(d -> out.accept("  " + d.name() + "  " + d.source() + "  " + verified(d.verifiedBy()) + (d.installed(store.home()) ? "" : "  jarがありません")));
        if (installed.isEmpty()) out.accept("  なし");
        out.accept("ダウンロードできる名前:");
        for (Catalog c : Catalog.ALL) out.accept("  " + c.name() + "  " + c.label() + " " + c.version() + "  ライセンス: " + c.license());
    }

    /** name は一覧の名前か、group:artifact:version。driverClass が null なら、jarから探す。 */
    void install(String name, String driverClass) throws IOException {
        Catalog known = Catalog.byName(name);
        String[] at = known != null ? new String[] {known.group(), known.artifact(), known.version()} : name.split(":");
        if (at.length != 3 || Stream.of(at).anyMatch(x -> !x.matches("[A-Za-z0-9_.-]+")))
            throw new Stop("名前が違います: " + name + "\n使える名前: " + String.join("、", Catalog.ALL.stream().map(Catalog::name).toList())
                    + "\nほかの製品や版は org.postgresql:postgresql:42.7.15 の形で指定するか、手元のjarを db-mcp driver add <jar> で登録してください");
        Catalog c = Catalog.byArtifact(at[0], at[1]);
        if (c != null && driverClass != null) throw new Stop("--class は、driver list にない製品だけに使えます");
        if (driverClass != null) checkClass(driverClass);
        String driverName = c != null ? c.name() : at[1].replaceAll("[^A-Za-z0-9_-]", "-");
        boolean pinned = c != null && c.version().equals(at[2]);
        String repository = store.settings().mavenRepository();
        removeOldDownloads();
        Path cache = Files.createTempDirectory(home.state(), "download");
        try (MavenDownload maven = new MavenDownload(repository, cache)) {
            t.print("入手元を調べています…");
            MavenDownload.Found found = maven.find(at[0], at[1], at[2]);
            t.print("");
            t.print("入手元: " + repository);
            for (int i = 0; i < found.artifacts().size(); i++) {
                Artifact a = found.artifacts().get(i);
                long size = maven.size(a);
                t.print((i == 0 ? "本体: " : "一緒に要るjar: ") + a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getVersion()
                        + "（" + (size < 0 ? "大きさ不明" : String.format("%.1f MB", size / 1048576.0)) + "）");
            }
            t.print("ライセンス: " + (c != null ? c.license() + "  " + c.licenseUrl()
                    : found.license() == null ? "記載なし。配布元で確かめてください" : found.license() + "  " + (found.licenseUrl() == null ? "" : found.licenseUrl())));
            t.print("版の確認: " + (pinned ? "中身がDB MCPに組み込んだSHA-256と同じかを確かめます" : "未確認の版です。壊れていないことは確かめますが、本物かどうかまでは確かめられません"));
            noticeReplacing(driverName);
            if (!t.confirm("ライセンスを確かめました。ダウンロードして登録しますか", false)) throw new Stop("やめました。何も登録していません");

            List<Path> files = new ArrayList<>();
            for (Artifact a : found.artifacts()) {
                Path f = maven.download(a);
                String wanted = files.isEmpty() ? c == null ? null : c.sha256() : Catalog.COMPANIONS.get(a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getVersion());
                if (pinned && wanted == null)
                    throw new Stop(a.getArtifactId() + " は、DB MCPの一覧にないjarです。登録していません。DB MCPの不具合なので、知らせてください");
                if (pinned && !sha256(f).equals(wanted))
                    throw new Stop(a.getArtifactId() + " のjarが、DB MCPに組み込んだSHA-256と違います。登録していません。入手元を確かめてください");
                files.add(f);
            }
            register(driverName, files, c != null ? c.driverClass() : driverClass(files, driverClass), String.join(":", at), pinned ? "builtin" : "repository");
        } finally {
            deleteTree(cache);
        }
    }

    /** given と driverClass が null なら尋ねる。 */
    void add(List<Path> jars, String given, String driverClass) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path j : jars) {
            Path p = j.toAbsolutePath().normalize();
            if (!Files.isRegularFile(p) || !p.toString().endsWith(".jar")) throw new Stop("jarがありません: " + j);
            files.add(p);
        }
        if (given != null && !ConnectionConfig.NAME.matcher(given).matches()) throw new Stop("--name: " + NAME_RULE);
        String stem = files.getFirst().getFileName().toString().replaceFirst("(-\\d.*)?\\.jar$", "").replaceAll("[^A-Za-z0-9_-]", "-");
        String name = given != null ? given : t.ask("ドライバの名前", stem, x -> ConnectionConfig.NAME.matcher(x).matches() ? null : NAME_RULE);
        String found = driverClass(files, driverClass);
        t.print("");
        t.print("登録する内容:");
        t.print("  名前: " + name);
        files.forEach(f -> t.print("  jar: " + f));
        t.print("  ドライバのクラス: " + found);
        noticeReplacing(name);
        t.print("jarは、あなたの権限で動くプログラムです。入手元の分かるものだけを登録してください。");
        if (!t.confirm("このjarを登録しますか", false)) throw new Stop("やめました。何も登録していません");
        register(name, files, found, files.getFirst().toString(), "none");
    }

    private void noticeReplacing(String name) {
        if (!Files.exists(home.driverConfig(name))) return;
        DriverConfig old = store.drivers().get(name);
        t.print("登録済みのドライバ " + name + (old == null ? "" : "（" + old.source() + "）") + " を置き換えます。使っている接続先は、db-mcp connection review での承認し直しが要ります。");
    }

    private void register(String name, List<Path> files, String driverClass, String source, String verifiedBy) throws IOException {
        List<Jar> jars = new ArrayList<>();
        for (Path f : files) {
            String sha = sha256(f);
            Path to = home.drivers().resolve(sha).resolve(f.getFileName().toString());
            SecureFiles.createDirectory(to.getParent());
            SecureFiles.write(to, Files.readAllBytes(f));
            if (!sha256(to).equals(sha)) throw new Stop("写している間にjarが変わりました。やり直してください");
            jars.add(new Jar(to.getFileName().toString(), sha));
        }
        DriverConfig d = new DriverConfig(name, driverClass, Catalog.profileOf(driverClass), source, verifiedBy, jars);
        SecureFiles.write(home.driverConfig(name), d.toToml());
        t.print("登録しました: " + name + "（" + verified(verifiedBy) + "）");
        for (Jar j : jars) t.print("  " + j.file() + "  SHA-256 " + j.sha256());
        if (Catalog.ALL.stream().noneMatch(c -> c.driverClass().equals(d.driverClass())))
            t.print("  PostgreSQL、SQLite、H2のほかは、動くことを保証していません。");
        if (d.profile().equals("generic")) t.print("  この製品には専用の対応がないので、共通の方法で読みます。");
    }

    private static void checkClass(String given) {
        if (!given.matches(CLASS_NAME)) throw new Stop("--class: " + CLASS_RULE + ": " + given + "（例: com.example.Driver）");
    }

    private String driverClass(List<Path> files, String given) throws IOException {
        if (given != null) {
            checkClass(given);
            for (Path f : files)
                try (JarFile jar = new JarFile(f.toFile())) {
                    if (jar.getEntry(given.replace('.', '/') + ".class") != null) return given;
                }
            throw new Stop("--class: " + given + " は、jarの中にありません");
        }
        Set<String> found = new LinkedHashSet<>();
        for (Path f : files) found.addAll(driverClasses(f));
        if (found.size() == 1) return found.iterator().next();
        if (found.isEmpty())
            return t.ask("jarの中に登録情報がありません。ドライバのクラス名", null, x -> x.matches(CLASS_NAME) ? null : CLASS_RULE);
        List<String> list = List.copyOf(found);
        return list.get(t.choose("ドライバのクラスが複数あります", list, -1));
    }

    static List<String> driverClasses(Path jar) throws IOException {
        try (JarFile f = new JarFile(jar.toFile())) {
            ZipEntry e = f.getEntry("META-INF/services/java.sql.Driver");
            if (e == null) return List.of();
            return new String(f.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(l -> l.replaceFirst("#.*", "").strip()).filter(l -> !l.isEmpty()).distinct().toList();
        }
    }

    private static String verified(String by) {
        return switch (by) {
            case "builtin" -> "組み込みのSHA-256と一致";
            case "repository" -> "未確認の版";
            default -> "手元のjar";
        };
    }

    static String sha256(Path p) throws IOException {
        try (var in = Files.newInputStream(p)) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            in.transferTo(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), d));
            return HexFormat.of().formatHex(d.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 途中で止められたダウンロードの残り。ほかの端末で進行中のものを消さないよう、1日たったものだけ。 */
    private void removeOldDownloads() throws IOException {
        java.time.Instant limit = java.time.Instant.now().minus(java.time.Duration.ofDays(1));
        try (Stream<Path> s = Files.list(home.state())) {
            for (Path p : s.filter(x -> x.getFileName().toString().startsWith("download")).toList())
                if (Files.isDirectory(p) && Files.getLastModifiedTime(p).toInstant().isBefore(limit)) deleteTree(p);
        }
    }

    /** 自分で作った作業用のフォルダだけに使う。 */
    static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
