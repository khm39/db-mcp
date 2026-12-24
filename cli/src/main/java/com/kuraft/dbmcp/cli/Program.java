package com.kuraft.dbmcp.cli;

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

/** ~/.db-mcp に置くプログラム（app/db-mcp.jar）と、それを起動する bin/db-mcp。 */
final class Program {
    static final boolean WINDOWS = java.io.File.separatorChar == '\\';
    static final List<String> JAVA_OPTIONS = List.of("-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx512m", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-Djava.awt.headless=true");

    private final Home home;
    /** 今動いているjar。jarから動いていなければ null。 */
    private final Path running;

    Program(Home home, Path running) {
        this.home = home;
        this.running = running;
    }

    private Path jar() { return home.app().resolve("db-mcp.jar"); }

    Path script() { return home.bin().resolve(WINDOWS ? "db-mcp.cmd" : "db-mcp"); }

    boolean installed() { return Files.isRegularFile(jar()) && Files.isRegularFile(script()); }

    /** 今動いているものを、置くか置き換える必要があるか。 */
    boolean needsCopy() throws IOException { return running != null && !(Files.isRegularFile(jar()) && Files.isSameFile(jar(), running)); }

    void copy() throws IOException {
        Path temp = Files.createTempFile(home.app(), "db-mcp", ".tmp");
        try {
            Files.copy(running, temp, StandardCopyOption.REPLACE_EXISTING);
            SecureFiles.restrict(temp, false);
            Files.move(temp, jar(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new Stop("プログラムを置き換えられません。Claude Codeを閉じてから、もう一度実行してください: " + e.getMessage());
        } finally {
            Files.deleteIfExists(temp);
        }
        SecureFiles.write(script(), WINDOWS ? windowsScript(java()) : unixScript(java()));
        if (Files.getFileAttributeView(script(), PosixFileAttributeView.class) != null)
            Files.setPosixFilePermissions(script(), PosixFilePermissions.fromString("rwx------"));
    }

    private static String java() { return Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString(); }

    /** 入れたときのJavaがなくなっていたら、PATHのJavaを使う。 */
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
        // 端末の文字コードに合わせて出力させるため、stdout.encoding は serve のときだけ登録側で指定する。
        String options = String.join(" ", JAVA_OPTIONS.stream().filter(o -> !o.startsWith("-Dstd")).toList());
        return "@echo off\r\nset \"DB_MCP_JAVA=" + java + "\"\r\nif not exist \"%DB_MCP_JAVA%\" set \"DB_MCP_JAVA=java\"\r\n"
                + "\"%DB_MCP_JAVA%\" " + options + " -jar \"%~dp0..\\app\\db-mcp.jar\" %*\r\n";
    }

    /** Claude Codeが起動するコマンド。Windowsでは .cmd を直接起動できないので、Javaを直接呼ぶ。 */
    List<String> serveCommand() {
        if (!WINDOWS) return List.of(script().toString(), "serve");
        List<String> c = new ArrayList<>(List.of(java()));
        c.addAll(JAVA_OPTIONS);
        c.addAll(List.of("-jar", jar().toString(), "serve"));
        return c;
    }

    /** Claude Codeに登録されているコマンドが、このプログラムのものか。 */
    boolean isServeCommand(List<String> command) {
        return command.contains("serve") && command.stream().anyMatch(a -> a.equals(script().toString()) || a.equals(jar().toString()));
    }
}
