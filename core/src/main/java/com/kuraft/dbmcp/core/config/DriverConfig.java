package com.kuraft.dbmcp.core.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** config/drivers/NAME.toml */
public record DriverConfig(String name, String driverClass, String profile, String source, String verifiedBy, List<Jar> jars) {
    public record Jar(String file, String sha256) {}

    public static final Set<String> PROFILES = Set.of("postgresql", "sqlite", "h2", "mysql", "generic");

    static DriverConfig read(Path file, String name, List<String> problems) {
        Toml t = Toml.read(file, problems);
        if (!problems.isEmpty()) return null;
        t.allow("name", "class", "profile", "source", "verified_by", "jars");
        if (!t.required("name").equals(name)) problems.add("name differs from the file name");
        String profile = t.text("profile", "generic");
        if (!PROFILES.contains(profile)) problems.add("profile must be postgresql, sqlite, h2, mysql or generic");
        String verified = t.text("verified_by", "none");
        if (!Set.of("builtin", "repository", "none").contains(verified)) problems.add("verified_by must be builtin, repository or none");
        List<Jar> jars = new ArrayList<>();
        for (Toml j : t.tables("jars")) {
            j.allow("file", "sha256");
            Jar jar = new Jar(j.required("file"), j.required("sha256"));
            if (!jar.file.matches("[^/\\\\:]+\\.jar")) problems.add("jars.file must be only the file name of a jar");
            if (!jar.sha256.matches("[0-9a-f]{64}")) problems.add("jars.sha256 does not have the right form");
            jars.add(jar);
        }
        return new DriverConfig(name, t.required("class"), profile, t.text("source", ""), verified, List.copyOf(jars));
    }

    public Path path(Home home, Jar jar) { return home.drivers().resolve(jar.sha256).resolve(jar.file); }

    public boolean installed(Home home) { return jars.stream().allMatch(j -> Files.isRegularFile(path(home, j))); }

    public Map<String, Object> canonical() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("class", driverClass);
        m.put("profile", profile);
        m.put("jars", jars.stream().map(j -> j.file + " " + j.sha256).toList());
        return m;
    }

    public String toToml() {
        StringBuilder b = new StringBuilder();
        b.append("name = ").append(Toml.quote(name)).append('\n');
        b.append("class = ").append(Toml.quote(driverClass)).append('\n');
        b.append("profile = ").append(Toml.quote(profile)).append('\n');
        b.append("source = ").append(Toml.quote(source)).append('\n');
        b.append("verified_by = ").append(Toml.quote(verifiedBy)).append('\n');
        for (Jar j : jars)
            b.append("\n[[jars]]\nfile = ").append(Toml.quote(j.file)).append("\nsha256 = ").append(Toml.quote(j.sha256)).append('\n');
        return b.toString();
    }
}
