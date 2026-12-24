package com.kuraft.dbmcp.core.secret;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.ConnectionConfig;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** Stores encrypted passwords. A password cannot be retrieved if the connection, purpose, URL or user name has changed. */
public final class Vault {
    private static final TypeReference<TreeMap<String, Map<String, String>>> TYPE = new TypeReference<>() {};

    private final Home home;

    public Vault(Home home) { this.home = home; }

    public void put(Key key, ConnectionConfig c, Use use, char[] password) throws IOException {
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        byte[] data = crypt(Cipher.ENCRYPT_MODE, key, nonce, c, use, new String(password).getBytes(StandardCharsets.UTF_8));
        update(m -> m.put(id(c.name(), use), Map.of("nonce", Base64.getEncoder().encodeToString(nonce), "data", Base64.getEncoder().encodeToString(data))));
    }

    public String get(Key key, ConnectionConfig c, Use use) throws DbmcpException {
        try {
            Map<String, String> e = read().get(id(c.name(), use));
            if (e == null) throw unavailable("No password is stored", c);
            byte[] data = crypt(Cipher.DECRYPT_MODE, key, Base64.getDecoder().decode(e.get("nonce")), c, use, Base64.getDecoder().decode(e.get("data")));
            if (data == null) throw unavailable("The password cannot be decrypted. The URL, the user name or the key differs from when it was stored", c);
            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException | JacksonException | IllegalArgumentException | NullPointerException e) {
            throw unavailable("The file with the stored passwords cannot be read", c);
        }
    }

    public void remove(String connection) throws IOException {
        update(m -> { for (Use u : Use.values()) m.remove(id(connection, u)); });
    }

    private interface Change { void apply(Map<String, Map<String, String>> entries); }

    private void update(Change change) throws IOException {
        SecureFiles.locked(home.state().resolve("lock"), () -> {
            Map<String, Map<String, String>> m = read();
            change.apply(m);
            SecureFiles.write(home.vault(), Frames.JSON.writeValueAsString(m) + "\n");
            return null;
        });
    }

    private TreeMap<String, Map<String, String>> read() throws IOException {
        if (!Files.exists(home.vault())) return new TreeMap<>();
        return Frames.JSON.readValue(Files.readString(home.vault()), TYPE);
    }

    private static String id(String connection, Use use) { return connection + "/" + use.key(); }

    /** When decrypting, returns null if the content bound to the password differs. */
    private static byte[] crypt(int mode, Key key, byte[] nonce, ConnectionConfig c, Use use, byte[] input) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key.aes(), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(Frames.JSON.writeValueAsBytes(List.of("db-mcp-vault-v1", c.name(), use.key(), c.url(), c.account(use).user())));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException e) {
            if (mode == Cipher.DECRYPT_MODE) return null;
            throw new IllegalStateException(e);
        }
    }

    private static DbmcpException unavailable(String why, ConnectionConfig c) {
        return new DbmcpException(ErrorCode.SECRET_UNAVAILABLE, why, "db-mcp connection password " + c.name());
    }
}
