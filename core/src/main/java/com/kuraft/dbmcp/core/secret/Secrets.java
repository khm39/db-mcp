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

/** Gets the password in the way that the connection's settings say. */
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

    /** Runs the command without a shell and uses the first line of its standard output. The content is never included in errors. */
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
            if (!p.waitFor(COMMAND_SECONDS, TimeUnit.SECONDS)) throw failed("It took too long");
            if (p.exitValue() != 0) throw failed("The exit code was " + p.exitValue());
            String line = new String(output.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8).lines().findFirst().orElse("");
            if (line.isEmpty()) throw failed("It printed nothing");
            return line;
        } catch (IOException e) {
            throw failed("The command cannot be started: " + a.command().getFirst());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failed("It was stopped");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw failed("Its output cannot be read");
        } finally {
            if (p != null) p.destroyForcibly();
        }
    }

    private static DbmcpException failed(String why) {
        return new DbmcpException(ErrorCode.SECRET_UNAVAILABLE, "secret_command did not provide the password. " + why);
    }
}
