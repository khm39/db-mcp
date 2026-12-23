package dbmcp.cli;

import java.util.List;

/** 名前だけで入れられるドライバ。版とSHA-256は組み込みで決めてある。tested は、その製品につないで試したもの。 */
record Catalog(String name, String label, String group, String artifact, String version, String sha256, String driverClass, String profile,
        String license, String licenseUrl, String urlExample, boolean tested) {

    /** 一緒に要るjarのうち、中身を決めてあるもの。 */
    static final java.util.Map<String, String> COMPANIONS = java.util.Map.of(
            "org.checkerframework:checker-qual:3.55.1", "857658c8bdcbff794949a8d9922f88d63ee3751c203c7cd7d21ea97f9e745288",
            "com.google.protobuf:protobuf-java:4.36.1", "26434a93561a1a44bf7157b2630fa73a5b4d8df20e94df167bc03fcd14abd7e4");

    static final List<Catalog> ALL = List.of(
        new Catalog("postgresql", "PostgreSQL", "org.postgresql", "postgresql", "42.7.15", "9776fca62dfc84f312d5c1aff9791f6f3cf56d518a8eca4a3a8dca7a95ef8881",
            "org.postgresql.Driver", "postgresql", "BSD-2-Clause", "https://jdbc.postgresql.org/license/", "jdbc:postgresql://localhost:5432/データベース名", true),
        new Catalog("mysql", "MySQL", "com.mysql", "mysql-connector-j", "26.10.0", "cef70caf532833c9ab8f41f74773ce22c08bf503fad215c9c2ee1e9db87e759e",
            "com.mysql.cj.jdbc.Driver", "mysql", "GPLv2（例外条項付き）", "https://github.com/mysql/mysql-connector-j", "jdbc:mysql://localhost:3306/データベース名", true),
        new Catalog("mariadb", "MariaDB", "org.mariadb.jdbc", "mariadb-java-client", "4.0.0", "bb1211dac59ef4c54b7a8ad4755a913d36d2e81b34ca1d4cb9ffa9d5633df01f",
            "org.mariadb.jdbc.Driver", "mysql", "LGPL-2.1以降", "https://github.com/mariadb-corporation/mariadb-connector-j", "jdbc:mariadb://localhost:3306/データベース名", false),
        new Catalog("sqlserver", "SQL Server", "com.microsoft.sqlserver", "mssql-jdbc", "13.6.3.jre11", "68d62bf746aebd53379d85d98dcf52f71c1ea959341f3e649bd15eedd43964a6",
            "com.microsoft.sqlserver.jdbc.SQLServerDriver", "generic", "MIT", "https://github.com/microsoft/mssql-jdbc", "jdbc:sqlserver://localhost:1433;databaseName=データベース名;encrypt=true", false),
        new Catalog("oracle", "Oracle", "com.oracle.database.jdbc", "ojdbc11", "23.26.4.0.0", "df977e9291499cd4ceee7d577462c285987dd2ad0216637c0865eb98956a9e6e",
            "oracle.jdbc.OracleDriver", "generic", "Oracle独自の無償ライセンス", "https://www.oracle.com/downloads/licenses/oracle-free-license.html", "jdbc:oracle:thin:@//localhost:1521/サービス名", false),
        new Catalog("h2", "H2", "com.h2database", "h2", "2.6.260", "f56d88d44918981255857ae400f0df7f81cc4b085dd93b0aedccd76f76b9dbc7",
            "org.h2.Driver", "generic", "MPL 2.0 または EPL 1.0", "https://h2database.com/html/license.html", "jdbc:h2:/ファイルの場所", true));

    static Catalog byName(String name) { return ALL.stream().filter(c -> c.name.equals(name)).findFirst().orElse(null); }

    static Catalog byArtifact(String group, String artifact) {
        return ALL.stream().filter(c -> c.group.equals(group) && c.artifact.equals(artifact)).findFirst().orElse(null);
    }

    static String profileOf(String driverClass) {
        return ALL.stream().filter(c -> c.driverClass.equals(driverClass)).map(Catalog::profile).findFirst().orElse("generic");
    }
}
