package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.eclipse.aether.artifact.Artifact;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CatalogTest {
    private static void put(Path repo, String artifact, String dependencies) throws Exception {
        Path d = Files.createDirectories(repo.resolve("g/" + artifact + "/1"));
        byte[] pom = ("<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>" + artifact + "</artifactId><version>1</version><dependencies>" + dependencies + "</dependencies></project>").getBytes();
        Files.write(d.resolve(artifact + "-1.pom"), pom);
        Files.writeString(d.resolve(artifact + "-1.pom.sha1"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(pom)));
    }

    private static String needs(String artifact, String more) { return "<dependency><groupId>g</groupId><artifactId>" + artifact + "</artifactId><version>1</version>" + more + "</dependency>"; }

    @Test void followsOnlyWhatIsNeeded(@TempDir Path dir) throws Exception {
        Path repo = dir.resolve("repo");
        put(repo, "main", needs("part", "<scope>runtime</scope>") + needs("absent1", "<optional>true</optional>") + needs("absent2", "<scope>test</scope>") + needs("absent3", "<scope>provided</scope>"));
        put(repo, "part", "");
        try (MavenDownload m = new MavenDownload(repo.toUri().toString(), dir.resolve("cache"))) {
            assertEquals(List.of("main", "part"), m.find("g", "main", "1").artifacts().stream().map(Artifact::getArtifactId).toList());
        }
    }

    /** If a description file is not available, fails instead of silently leaving out jars that are needed. */
    @Test void missingDescriptorIsAnError(@TempDir Path dir) throws Exception {
        Path repo = dir.resolve("repo");
        put(repo, "main", needs("part", ""));
        try (MavenDownload m = new MavenDownload(repo.toUri().toString(), dir.resolve("cache"))) {
            assertThrows(java.io.IOException.class, () -> m.find("g", "main", "1"));
            assertThrows(java.io.IOException.class, () -> m.find("g", "nothing", "1"));
            put(repo, "part", ""); // Once it becomes available, the same instance succeeds
            assertEquals(2, m.find("g", "main", "1").artifacts().size());
        }
    }

    /** All other required jars are in the list. Connects to Maven Central, so run it with ./gradlew networkTest only after raising a version. */
    @Tag("network")
    @Test void everyCompanionIsPinned(@TempDir Path cache) {
        List<String> problems = Catalog.ALL.parallelStream().map(c -> {
            try (MavenDownload m = new MavenDownload("https://repo.maven.apache.org/maven2/", cache.resolve(c.name()))) {
                List<Artifact> all = m.find(c.group(), c.artifact(), c.version()).artifacts();
                System.out.println(c.name() + ": " + all);
                List<String> missing = all.stream().skip(1).map(a -> a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getVersion())
                        .filter(a -> !Catalog.COMPANIONS.containsKey(a)).toList();
                return missing.isEmpty() ? "" : c.name() + " " + missing;
            } catch (Exception e) {
                return c.name() + " " + e;
            }
        }).filter(x -> !x.isEmpty()).toList();
        assertEquals(List.of(), problems);
    }
}
