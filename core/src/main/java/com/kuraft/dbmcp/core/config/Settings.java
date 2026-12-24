package com.kuraft.dbmcp.core.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** config/settings.toml. Uses the defaults if it does not exist. */
public record Settings(Limits limits, int logKeepDays, int changeKeepDays, String mavenRepository, Path keyFile, List<String> problems) {
    public static final String MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2/";
    private static final int LOG_DAYS = 90, CHANGE_DAYS = 14;

    public static Settings load(Home home) {
        List<String> problems = new ArrayList<>();
        Path key = home.secrets().resolve("key");
        if (!Files.exists(home.settings())) return new Settings(Limits.DEFAULT, LOG_DAYS, CHANGE_DAYS, MAVEN_CENTRAL, key, problems);
        Toml t = Toml.read(home.settings(), problems);
        t.allow("key_file", "limits", "log", "maven");
        Toml log = t.table("log");
        log.allow("keep_days", "keep_changes_days");
        Toml maven = t.table("maven");
        maven.allow("repository");
        String repository = maven.text("repository", MAVEN_CENTRAL);
        if (!repository.startsWith("https://") && !repository.startsWith("file:///")) problems.add("maven.repository must be a URL that starts with https:// or file:///");
        String keyFile = t.text("key_file", null);
        if (keyFile != null) {
            key = Path.of(keyFile.startsWith("~/") ? System.getProperty("user.home") + keyFile.substring(1) : keyFile);
            if (!key.isAbsolute()) problems.add("key_file must be a location that starts with / or ~/");
        }
        return new Settings(Limits.read(t.table("limits"), Limits.DEFAULT), log.integer("keep_days", LOG_DAYS, 1, 3650),
                log.integer("keep_changes_days", CHANGE_DAYS, 1, 3650), repository, key, List.copyOf(problems));
    }
}
