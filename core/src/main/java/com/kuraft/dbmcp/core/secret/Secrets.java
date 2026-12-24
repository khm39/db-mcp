package com.kuraft.dbmcp.core.secret;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.ConnectionConfig;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Account;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 接続先の設定に合わせて、パスワードを取り出す。 */
public final class Secrets {
    private static final int COMMAND_SECONDS = 60;

    private final ConfigStore store;
    private final Vault vault;

    public Secrets(ConfigStore store) {
        this.store = store;
        this.vault = new Vault(store.home());
    }

    public String password(ConnectionConfig c, Use use) throws DbmcpException {
        Account a = c.account(use);
        return switch (a.secret()) {
            case NONE -> "";
            case VAULT -> vault.get(Key.load(store.settings().keyFile()), c, use);
            case COMMAND -> run(a);
        };
    }

    /** シェルを通さずに実行し、標準出力の1行目を使う。中身はエラーにも残さない。 */
    private static String run(Account a) throws DbmcpException {
        Process p = null;
        try {
            p = new ProcessBuilder(a.command()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            Process started = p;
            CompletableFuture<byte[]> output = CompletableFuture.supplyAsync(() -> {
                try {
                    return started.getInputStream().readNBytes(64 * 1024);
                } catch (IOException e) {
                    return new byte[0];
                }
            });
            if (!p.waitFor(COMMAND_SECONDS, TimeUnit.SECONDS)) throw failed("時間がかかりすぎました");
            if (p.exitValue() != 0) throw failed("終了コードは " + p.exitValue() + " でした");
            String line = new String(output.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8).lines().findFirst().orElse("");
            if (line.isEmpty()) throw failed("何も出力しませんでした");
            return line;
        } catch (IOException e) {
            throw failed("コマンドを起動できません: " + a.command().getFirst());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failed("止められました");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw failed("出力を読めません");
        } finally {
            if (p != null) p.destroyForcibly();
        }
    }

    private static DbmcpException failed(String why) {
        return new DbmcpException(ErrorCode.SECRET_UNAVAILABLE, "secret_command でパスワードを取り出せません。" + why);
    }
}
