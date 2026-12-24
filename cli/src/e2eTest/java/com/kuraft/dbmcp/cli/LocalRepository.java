package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.core.worker.TestDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;

/**
 * A Maven repository for the tests, made from the jars that the build prepared. Going to Maven Central in every test would run into its request limit.
 * The description files (POM) are made for the tests and hold only the items that are needed.
 */
final class LocalRepository {
    private LocalRepository() {}

    static Path build(Path repository) throws Exception {
        for (Catalog c : Catalog.ALL) put(repository, c.group(), c.artifact(), c.version(), c.name().equals("postgresql") ? Catalog.COMPANIONS.keySet() : Set.of());
        for (String companion : Catalog.COMPANIONS.keySet()) {
            String[] at = companion.split(":");
            put(repository, at[0], at[1], at[2], Set.of());
        }
        return repository;
    }

    private static void put(Path repository, String group, String artifact, String version, Iterable<String> needs) throws Exception {
        String name = artifact + "-" + version;
        Path jar = TestDb.jars().stream().filter(p -> p.getFileName().toString().equals(name + ".jar")).findFirst()
                .orElseThrow(() -> new AssertionError(name + ".jar is missing. Give the test drivers in gradle/libs.versions.toml the same versions as in Catalog.java"));
        StringBuilder dependencies = new StringBuilder(dependency("none", "optional-part", "1", "<optional>true</optional>"));
        for (String n : needs) {
            String[] at = n.split(":");
            dependencies.append(dependency(at[0], at[1], at[2], "<scope>runtime</scope>"));
        }
        Path directory = Files.createDirectories(repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version));
        write(directory.resolve(name + ".jar"), Files.readAllBytes(jar));
        write(directory.resolve(name + ".pom"), ("<project><modelVersion>4.0.0</modelVersion>" + gav(group, artifact, version)
                + "<dependencies>" + dependencies + "</dependencies></project>").getBytes());
    }

    private static String dependency(String group, String artifact, String version, String more) {
        return "<dependency>" + gav(group, artifact, version) + more + "</dependency>";
    }

    private static String gav(String group, String artifact, String version) {
        return "<groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId><version>" + version + "</version>";
    }

    private static void write(Path file, byte[] content) throws Exception {
        Files.write(file, content);
        Files.writeString(Path.of(file + ".sha1"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(content)));
    }
}
