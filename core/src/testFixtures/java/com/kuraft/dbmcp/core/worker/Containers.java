package com.kuraft.dbmcp.core.worker;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** 使い捨てのDBのコンテナ。使うときに1度だけ始まり、試験のプロセスが終わるとTestcontainersが片付ける。 */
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
        // MySQLContainer は、始まったかを確かめるためにドライバをクラスパスに求めるので、使わない
        static final GenericContainer<?> DB = new GenericContainer<>("mysql:8.4")
                .withEnv("MYSQL_ROOT_PASSWORD", ADMIN_PASSWORD).withExposedPorts(3306)
                .withCopyFileToContainer(sql("mysql.sql"), INIT)
                // 準備の間だけ動く一時のサーバーは port: 0 と書く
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
