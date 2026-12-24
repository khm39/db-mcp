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

/** コマンドが動く場所。設定のフォルダ、人のいる端末、動いているjar。 */
record Context(Home home) {
    ConfigStore store() { return new ConfigStore(home); }

    /** 設定のフォルダを作ってから開く。 */
    ConfigStore ready() throws IOException {
        home.create();
        return store();
    }

    /** 設定を変えるコマンドは、人が端末で打ったときだけ動かす。 */
    Terminal terminal() {
        Terminal t = Terminal.real();
        if (t == null) throw new Stop("このコマンドは、対話できる端末でだけ動きます。自分の端末で打ってください");
        return t;
    }

    /** 動いているjar。開発中に、jarにせずに動かしていれば null。 */
    static Path runningJar() {
        try {
            Path p = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isRegularFile(p) ? p : null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** 中に入っているドライバ用プロセスのjarを取り出す。版が違えば名前も違うので、動いているものを壊さない。 */
    Path workerJar() throws IOException {
        try (InputStream in = Main.class.getResourceAsStream("/db-mcp-worker.jar")) {
            if (in == null) throw new IOException("db-mcp-worker.jar が入っていません");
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
