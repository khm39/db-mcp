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
    private static final String NAME_RULE = "Use only letters, digits, - and _";
    private static final String CLASS_NAME = "[\\w$]+(\\.[\\w$]+)*", CLASS_RULE = "This is not a valid class name";

    private final ConfigStore store;
    private final Home home;
    private final Terminal t;

    Drivers(ConfigStore store, Terminal t) {
        this.store = store;
        this.home = store.home();
        this.t = t;
    }

    static void list(ConfigStore store, Consumer<String> out) {
        out.accept("Registered:");
        var installed = store.drivers();
        installed.values().forEach(d -> out.accept("  " + d.name() + "  " + d.source() + "  " + verified(d.verifiedBy()) + (d.installed(store.home()) ? "" : "  The jar is missing")));
        if (installed.isEmpty()) out.accept("  None");
        out.accept("Names you can download:");
        for (Catalog c : Catalog.ALL) out.accept("  " + c.name() + "  " + c.label() + " " + c.version() + "  License: " + c.license());
    }

    /** name is a name in the list, or group:artifact:version. If driverClass is null, looks for it in the jar. */
    void install(String name, String driverClass) throws IOException {
        Catalog known = Catalog.byName(name);
        String[] at = known != null ? new String[] {known.group(), known.artifact(), known.version()} : name.split(":");
        if (at.length != 3 || Stream.of(at).anyMatch(x -> !x.matches("[A-Za-z0-9_.-]+")))
            throw new Stop("Unknown name: " + name + "\nAvailable names: " + String.join(", ", Catalog.ALL.stream().map(Catalog::name).toList())
                    + "\nFor another product or version, use the form org.postgresql:postgresql:42.7.15, or register a jar you already have with db-mcp driver add <jar>");
        Catalog c = Catalog.byArtifact(at[0], at[1]);
        if (c != null && driverClass != null) throw new Stop("--class is only for products that driver list does not show");
        if (driverClass != null) checkClass(driverClass);
        String driverName = c != null ? c.name() : at[1].replaceAll("[^A-Za-z0-9_-]", "-");
        boolean pinned = c != null && c.version().equals(at[2]);
        String repository = store.settings().mavenRepository();
        removeOldDownloads();
        Path cache = Files.createTempDirectory(home.state(), "download");
        try (MavenDownload maven = new MavenDownload(repository, cache)) {
            t.print("Looking up the source…");
            MavenDownload.Found found = maven.find(at[0], at[1], at[2]);
            t.print("");
            t.print("Source: " + repository);
            for (int i = 0; i < found.artifacts().size(); i++) {
                Artifact a = found.artifacts().get(i);
                long size = maven.size(a);
                t.print((i == 0 ? "Driver: " : "Also needed: ") + a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getVersion()
                        + " (" + (size < 0 ? "unknown size" : String.format("%.1f MB", size / 1048576.0)) + ")");
            }
            t.print("License: " + (c != null ? c.license() + "  " + c.licenseUrl()
                    : found.license() == null ? "not stated. Check with the distributor" : found.license() + "  " + (found.licenseUrl() == null ? "" : found.licenseUrl())));
            t.print("Version check: " + (pinned ? "DB MCP checks that the content matches its built-in SHA-256" : "this version has not been verified. DB MCP checks that the download is not damaged, but cannot tell whether it is genuine"));
            noticeReplacing(driverName);
            if (!t.confirm("Have you checked the license, and do you want to download and register it?", false)) throw new Stop("Stopped. Nothing was registered");

            List<Path> files = new ArrayList<>();
            for (Artifact a : found.artifacts()) {
                Path f = maven.download(a);
                String wanted = files.isEmpty() ? c == null ? null : c.sha256() : Catalog.COMPANIONS.get(a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getVersion());
                if (pinned && wanted == null)
                    throw new Stop(a.getArtifactId() + " is a jar that is not in DB MCP's list. Nothing was registered. This is a bug in DB MCP, so please report it");
                if (pinned && !sha256(f).equals(wanted))
                    throw new Stop("The jar of " + a.getArtifactId() + " does not match the SHA-256 built into DB MCP. Nothing was registered. Check the source");
                files.add(f);
            }
            register(driverName, files, c != null ? c.driverClass() : driverClass(files, driverClass), String.join(":", at), pinned ? "builtin" : "repository");
        } finally {
            deleteTree(cache);
        }
    }

    /** Asks for given and driverClass if they are null. */
    void add(List<Path> jars, String given, String driverClass) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path j : jars) {
            Path p = j.toAbsolutePath().normalize();
            if (!Files.isRegularFile(p) || !p.toString().endsWith(".jar")) throw new Stop("There is no such jar: " + j);
            files.add(p);
        }
        if (given != null && !ConnectionConfig.NAME.matcher(given).matches()) throw new Stop("--name: " + NAME_RULE);
        String stem = files.getFirst().getFileName().toString().replaceFirst("(-\\d.*)?\\.jar$", "").replaceAll("[^A-Za-z0-9_-]", "-");
        String name = given != null ? given : t.ask("Name for the driver", stem, x -> ConnectionConfig.NAME.matcher(x).matches() ? null : NAME_RULE);
        String found = driverClass(files, driverClass);
        t.print("");
        t.print("To be registered:");
        t.print("  Name: " + name);
        files.forEach(f -> t.print("  jar: " + f));
        t.print("  Driver class: " + found);
        noticeReplacing(name);
        t.print("A jar is a program that runs with your permissions. Register only jars whose source you know.");
        if (!t.confirm("Register this jar?", false)) throw new Stop("Stopped. Nothing was registered");
        register(name, files, found, files.getFirst().toString(), "none");
    }

    private void noticeReplacing(String name) {
        if (!Files.exists(home.driverConfig(name))) return;
        DriverConfig old = store.drivers().get(name);
        t.print("This replaces the registered driver " + name + (old == null ? "" : " (" + old.source() + ")") + ". Connections that use it must be approved again with db-mcp connection review.");
    }

    private void register(String name, List<Path> files, String driverClass, String source, String verifiedBy) throws IOException {
        List<Jar> jars = new ArrayList<>();
        for (Path f : files) {
            String sha = sha256(f);
            Path to = home.drivers().resolve(sha).resolve(f.getFileName().toString());
            SecureFiles.createDirectory(to.getParent());
            SecureFiles.write(to, Files.readAllBytes(f));
            if (!sha256(to).equals(sha)) throw new Stop("The jar changed while it was being copied. Try again");
            jars.add(new Jar(to.getFileName().toString(), sha));
        }
        DriverConfig d = new DriverConfig(name, driverClass, Catalog.profileOf(driverClass), source, verifiedBy, jars);
        SecureFiles.write(home.driverConfig(name), d.toToml());
        t.print("Registered: " + name + " (" + verified(verifiedBy) + ")");
        for (Jar j : jars) t.print("  " + j.file() + "  SHA-256 " + j.sha256());
        if (Catalog.ALL.stream().noneMatch(c -> c.driverClass().equals(d.driverClass())))
            t.print("  Databases other than PostgreSQL, SQLite and H2 are not guaranteed to work.");
        if (d.profile().equals("generic")) t.print("  DB MCP has no special support for this product, so it uses the methods common to all databases.");
    }

    private static void checkClass(String given) {
        if (!given.matches(CLASS_NAME)) throw new Stop("--class: " + CLASS_RULE + ": " + given + " (for example com.example.Driver)");
    }

    private String driverClass(List<Path> files, String given) throws IOException {
        if (given != null) {
            checkClass(given);
            for (Path f : files)
                try (JarFile jar = new JarFile(f.toFile())) {
                    if (jar.getEntry(given.replace('.', '/') + ".class") != null) return given;
                }
            throw new Stop("--class: " + given + " is not in the jar");
        }
        Set<String> found = new LinkedHashSet<>();
        for (Path f : files) found.addAll(driverClasses(f));
        if (found.size() == 1) return found.iterator().next();
        if (found.isEmpty())
            return t.ask("The jar does not name its driver. Class name of the driver", null, x -> x.matches(CLASS_NAME) ? null : CLASS_RULE);
        List<String> list = List.copyOf(found);
        return list.get(t.choose("There are several driver classes", list, -1));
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
            case "builtin" -> "matches the built-in SHA-256";
            case "repository" -> "unverified version";
            default -> "local jar";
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

    /** What remains of interrupted downloads. Only after a day, so as not to delete one in progress in another terminal. */
    private void removeOldDownloads() throws IOException {
        java.time.Instant limit = java.time.Instant.now().minus(java.time.Duration.ofDays(1));
        try (Stream<Path> s = Files.list(home.state())) {
            for (Path p : s.filter(x -> x.getFileName().toString().startsWith("download")).toList())
                if (Files.isDirectory(p) && Files.getLastModifiedTime(p).toInstant().isBefore(limit)) deleteTree(p);
        }
    }

    /** Only for working folders that DB MCP created itself. */
    static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
