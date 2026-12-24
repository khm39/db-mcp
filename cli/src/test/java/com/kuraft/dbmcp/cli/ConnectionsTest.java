package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConnectionsTest {
    @Test void checksTheSqliteFile(@TempDir Path dir) throws Exception {
        assertNull(Connections.sqliteProblem(Files.writeString(dir.resolve("a.db"), "SQLite format 3\0 ...").toString()));
        assertNull(Connections.sqliteProblem("  " + Files.createFile(dir.resolve("empty.db")) + " "));
        assertTrue(Connections.sqliteProblem(Files.writeString(dir.resolve("b.db"), "SQLite?").toString()).contains("not a SQLite database"));
        assertTrue(Connections.sqliteProblem(dir.toString()).contains("The file does not exist"));
        assertTrue(Connections.sqliteProblem(dir.resolve("none.db").toString()).contains("The file does not exist"));
        assertTrue(Connections.sqliteProblem(dir + "/a.db?open_mode=6").contains("?"));
    }

    @Test void confirmationShowsHiddenCharacters() {
        assertEquals("ro\\u000a  Permissions\\u001b[2K\\u202e", Connections.visible("ro\n  Permissions\u001b[2K\u202e"));
        assertEquals("ユーザー a", Connections.visible("ユーザー a"));
    }

    @Test void argumentsAreStrippedLikeAnswers() {
        assertEquals("", new Connections.Login(" ", null, null).user());
        assertEquals("ro", new Connections.Login(" ro ", null, null).user());
    }

    @Test void knownDriversKeepTheirReading() {
        assertEquals("mysql", Catalog.profileOf("com.mysql.cj.jdbc.Driver"));
        assertEquals("sqlite", Catalog.profileOf("org.sqlite.JDBC"));
        assertEquals("h2", Catalog.profileOf("org.h2.Driver"));
        assertEquals("generic", Catalog.profileOf("oracle.jdbc.OracleDriver"));
    }
}
