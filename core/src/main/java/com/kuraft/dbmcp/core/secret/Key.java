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

/** パスワードの暗号と、設定の承認の印に使う鍵。 */
public final class Key {
    private final byte[] bytes;

    private Key(byte[] bytes) { this.bytes = bytes; }

    public static Key load(Path file) throws DbmcpException {
        try {
            if (!Files.exists(file)) throw unavailable("鍵のファイルがありません");
            if (!SecureFiles.isPrivate(file)) throw unavailable("鍵のファイルを本人以外も読める状態です。権限を本人だけにしてください");
            byte[] b = Base64.getDecoder().decode(Files.readString(file).strip());
            if (b.length != 32) throw unavailable("鍵の長さが違います");
            return new Key(b);
        } catch (IOException | IllegalArgumentException e) {
            throw unavailable("鍵のファイルを読めません");
        }
    }

    /** なければ乱数で作る。端末のコマンドだけが呼ぶ。 */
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

    /** 用途ごとに別の鍵を導いて、印を作る。 */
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
