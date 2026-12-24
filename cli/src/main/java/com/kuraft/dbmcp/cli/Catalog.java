package com.kuraft.dbmcp.cli;

import java.util.List;

/** The drivers that can be installed by name alone. Lists only products that were tested with a real connection. The versions and SHA-256 values are built in. */
record Catalog(String name, String label, String group, String artifact, String version, String sha256, String driverClass, String profile,
        String license, String licenseUrl, String urlExample) {

    /** The other required jars whose content is fixed. */
    static final java.util.Map<String, String> COMPANIONS = java.util.Map.of(
            "org.checkerframework:checker-qual:3.55.1", "857658c8bdcbff794949a8d9922f88d63ee3751c203c7cd7d21ea97f9e745288");

    /** Drivers that are not listed but have their own profile. */
    private static final java.util.Map<String, String> OTHER_PROFILES = java.util.Map.of("com.mysql.cj.jdbc.Driver", "mysql", "org.mariadb.jdbc.Driver", "mysql");

    static final List<Catalog> ALL = List.of(
        new Catalog("postgresql", "PostgreSQL", "org.postgresql", "postgresql", "42.7.15", "9776fca62dfc84f312d5c1aff9791f6f3cf56d518a8eca4a3a8dca7a95ef8881",
            "org.postgresql.Driver", "postgresql", "BSD-2-Clause", "https://jdbc.postgresql.org/license/", "jdbc:postgresql://localhost:5432/database_name"),
        new Catalog("sqlite", "SQLite", "org.xerial", "sqlite-jdbc", "3.55.0.0", "e3c658125a6faf6399baa84bb4418c739f4eab8266be9648c0c1a0df97ec2c0f",
            "org.sqlite.JDBC", "sqlite", "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0.txt", "jdbc:sqlite:/path/to/file"),
        new Catalog("h2", "H2", "com.h2database", "h2", "2.6.260", "f56d88d44918981255857ae400f0df7f81cc4b085dd93b0aedccd76f76b9dbc7",
            "org.h2.Driver", "h2", "MPL 2.0 or EPL 1.0", "https://h2database.com/html/license.html", "jdbc:h2:/path/to/file, without .mv.db at the end"));

    static Catalog byName(String name) { return ALL.stream().filter(c -> c.name.equals(name)).findFirst().orElse(null); }

    static Catalog byArtifact(String group, String artifact) {
        return ALL.stream().filter(c -> c.group.equals(group) && c.artifact.equals(artifact)).findFirst().orElse(null);
    }

    static String profileOf(String driverClass) {
        return ALL.stream().filter(c -> c.driverClass.equals(driverClass)).map(Catalog::profile).findFirst().orElse(OTHER_PROFILES.getOrDefault(driverClass, "generic"));
    }
}
