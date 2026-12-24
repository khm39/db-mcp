package com.kuraft.dbmcp.core.worker;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** Containers with temporary databases. They start once when first used, and Testcontainers removes them when the test process ends. */
final class Containers {
    static final String ADMIN = "admin", ADMIN_PASSWORD = "admin-pw";
    private static final String INIT = "/docker-entrypoint-initdb.d/shop.sql";

    private static final class Postgres {
        static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine")
                .withDatabaseName("postgres").withUsername(ADMIN).withPassword(ADMIN_PASSWORD)
                .withCopyFileToContainer(sql("postgresql.sql"), INIT);
        static { DB.start(); }
    }

    private static final class Mysql {
        // MySQLContainer needs the driver on the classpath to check that the database has started, so it is not used
        static final GenericContainer<?> DB = new GenericContainer<>("mysql:8.4")
                .withEnv("MYSQL_ROOT_PASSWORD", ADMIN_PASSWORD).withExposedPorts(3306)
                .withCopyFileToContainer(sql("mysql.sql"), INIT)
                // The temporary server that runs only during the preparation says port: 0
                .waitingFor(Wait.forLogMessage(".*ready for connections.* port: 3306 .*", 1));
        static { DB.start(); }
    }

    private Containers() {}

    private static MountableFile sql(String name) {
        return MountableFile.forClasspathResource("com/kuraft/dbmcp/core/worker/" + name, 0644);
    }

    static String postgresUrl(String database) {
        return "jdbc:postgresql://" + Postgres.DB.getHost() + ":" + Postgres.DB.getMappedPort(5432) + "/" + database;
    }

    static String mysqlUrl() {
        return "jdbc:mysql://" + Mysql.DB.getHost() + ":" + Mysql.DB.getMappedPort(3306) + "/shop?allowPublicKeyRetrieval=true&useSSL=false";
    }
}
