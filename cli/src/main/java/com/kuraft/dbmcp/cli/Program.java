package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.App.Registration;
import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The program in ~/.db-mcp (app/db-mcp.jar), and bin/db-mcp, which starts it. */
final class Program {
    /** The name to register with the apps. */
    static final String NAME = "db-mcp";
    static final boolean WINDOWS = java.io.File.separatorChar == '\\';
    static final List<String> JAVA_OPTIONS = List.of("-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx512m", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-Djava.awt.headless=true");

    private final Home home;
    /** The jar that is running now. Null if the program was not started from a jar. */
    private final Path running;

    Program(Home home, Path running) {
        this.home = home;
        this.running = running;
    }

    private Path jar() { return home.app().resolve("db-mcp.jar"); }

    Path script() { return home.bin().resolve(WINDOWS ? "db-mcp.cmd" : "db-mcp"); }

    boolean installed() { return Files.isRegularFile(jar()) && Files.isRegularFile(script()); }

    /** Whether the running program still has to be installed or has to replace the installed one. */
    boolean needsCopy() throws IOException { return running != null && !(Files.isRegularFile(jar()) && Files.isSameFile(jar(), running)); }

    void copy() throws IOException {
        Path temp = Files.createTempFile(home.app(), "db-mcp", ".tmp");
        try {
            Files.copy(running, temp, StandardCopyOption.REPLACE_EXISTING);
            SecureFiles.restrict(temp, false);
            Files.move(temp, jar(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new Stop("The program could not be replaced. Close the apps that use DB MCP and run the command again: " + e.getMessage());
        } finally {
            Files.deleteIfExists(temp);
        }
        SecureFiles.write(script(), WINDOWS ? windowsScript(java()) : unixScript(java()));
        if (Files.getFileAttributeView(script(), PosixFileAttributeView.class) != null)
            Files.setPosixFilePermissions(script(), PosixFilePermissions.fromString("rwx------"));
    }

    private static String java() { return Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString(); }

    /** If the Java from the time of installation is gone, uses the Java in PATH. */
    private static String unixScript(String java) {
        return """
            #!/bin/sh
            java='%s'
            [ -x "$java" ] || java=java
            dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
            exec "$java" %s -jar "$dir/app/db-mcp.jar" "$@"
            """.formatted(java.replace("'", "'\\''"), String.join(" ", JAVA_OPTIONS));
    }

    private static String windowsScript(String java) {
        // So that the output matches the terminal's encoding, stdout.encoding is set only for serve, in the registration.
        String options = String.join(" ", JAVA_OPTIONS.stream().filter(o -> !o.startsWith("-Dstd")).toList());
        return "@echo off\r\nset \"DB_MCP_JAVA=" + java + "\"\r\nif not exist \"%DB_MCP_JAVA%\" set \"DB_MCP_JAVA=java\"\r\n"
                + "\"%DB_MCP_JAVA%\" " + options + " -jar \"%~dp0..\\app\\db-mcp.jar\" %*\r\n";
    }

    /** The command that the app starts. An app on Windows cannot start a .cmd directly, so this calls Java itself. */
    List<String> serveCommand() {
        if (!WINDOWS) return List.of(script().toString(), "serve");
        List<String> c = new ArrayList<>(List.of(java()));
        c.addAll(JAVA_OPTIONS);
        c.addAll(List.of("-jar", jar().toString(), "serve"));
        return c;
    }

    /** How to start the server, as written in the app's settings. */
    ObjectNode entry() {
        List<String> command = serveCommand();
        ObjectNode n = JsonMapper.shared().createObjectNode().put("command", command.getFirst());
        ArrayNode args = n.putArray("args");
        command.subList(1, command.size()).forEach(args::add);
        return n;
    }

    /** Whether this program is registered in mcpServers in the app's settings. */
    Registration registration(JsonNode settings) {
        JsonNode n = settings.path("mcpServers").path(NAME);
        if (n.isMissingNode()) return Registration.MISSING;
        List<String> command = new ArrayList<>(List.of(n.path("command").asString("")));
        n.path("args").forEach(a -> command.add(a.asString("")));
        boolean ours = command.contains("serve") && command.stream().anyMatch(a -> a.equals(script().toString()) || a.equals(jar().toString()));
        return ours ? Registration.OK : Registration.OTHER;
    }
}
