package com.kuraft.dbmcp.core.secret;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.SecureFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The key used to encrypt passwords and to mark approved settings. */
public final class Key {
    private final byte[] bytes;

    private Key(byte[] bytes) { this.bytes = bytes; }

    public static Key load(Path file) throws DbmcpException {
        try {
            if (!Files.exists(file)) throw unavailable("The key file is missing");
            if (!SecureFiles.isPrivate(file)) throw unavailable("Others can read the key file. Restrict its permissions to yourself");
            byte[] b = Base64.getDecoder().decode(Files.readString(file).strip());
            if (b.length != 32) throw unavailable("The key has the wrong length");
            return new Key(b);
        } catch (IOException | IllegalArgumentException e) {
            throw unavailable("The key file cannot be read");
        }
    }

    /** Creates a random key if there is none. Only terminal commands call this. */
    public static Key loadOrCreate(Path file) throws DbmcpException, IOException {
        if (!Files.exists(file)) {
            if (!Files.isDirectory(file.getParent())) SecureFiles.createDirectory(file.getParent());
            byte[] b = new byte[32];
            new SecureRandom().nextBytes(b);
            SecureFiles.write(file, Base64.getEncoder().encodeToString(b) + "\n");
        }
        return load(file);
    }

    SecretKeySpec aes() { return new SecretKeySpec(bytes, "AES"); }

    /** Derives a separate key for each purpose and makes a mark with it. */
    public String mac(String purpose, String text) {
        byte[] derived = hmac(bytes, "db-mcp/" + purpose + "/v1");
        return Base64.getEncoder().encodeToString(hmac(derived, text));
    }

    private static byte[] hmac(byte[] key, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static DbmcpException unavailable(String why) { return new DbmcpException(ErrorCode.SECRET_UNAVAILABLE, why); }
}
