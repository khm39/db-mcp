package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Where a command runs: the settings folder, the terminal with a person and the running jar. */
record Context(Home home) {
    ConfigStore store() { return new ConfigStore(home); }

    /** Creates the settings folder and opens it. */
    ConfigStore ready() throws IOException {
        home.create();
        return store();
    }

    /** Commands that change settings run only when a person types them in a terminal. */
    Terminal terminal() {
        Terminal t = Terminal.real();
        if (t == null) throw new Stop("This command works only in an interactive terminal. Type it in your own terminal");
        return t;
    }

    /** The running jar. Null if the program was started without a jar during development. */
    static Path runningJar() {
        try {
            Path p = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isRegularFile(p) ? p : null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** Extracts the jar of the driver process from inside. The name differs for each version, so this never damages one that is running. */
    Path workerJar() throws IOException {
        try (InputStream in = Main.class.getResourceAsStream("/db-mcp-worker.jar")) {
            if (in == null) throw new IOException("db-mcp-worker.jar is not included");
            byte[] content = in.readAllBytes();
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
            Path target = home.app().resolve("db-mcp-worker-" + sha.substring(0, 12) + ".jar");
            if (!Files.exists(target) || !Drivers.sha256(target).equals(sha)) {
                SecureFiles.createDirectory(home.app());
                SecureFiles.write(target, content);
            }
            return target;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
