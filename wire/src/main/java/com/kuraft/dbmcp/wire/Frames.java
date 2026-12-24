package com.kuraft.dbmcp.wire;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 本体とドライバ用プロセスの通信。先頭4バイトが長さ、続きがUTF-8のJSON。 */
public final class Frames {
    public static final int PROTOCOL = 1;
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    public static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private Frames() {}

    /** 形が崩れたとき。相手のプロセスは信用できないので止める。 */
    public static final class BrokenFrameException extends IOException {
        public BrokenFrameException(String message) { super(message); }
    }

    public static void write(OutputStream out, Map<String, ?> message) throws IOException {
        byte[] body = JSON.writeValueAsBytes(message);
        if (body.length > MAX_BYTES) throw new BrokenFrameException("1件が大きすぎます: " + body.length + "バイト");
        byte[] frame = ByteBuffer.allocate(4 + body.length).putInt(body.length).put(body).array();
        synchronized (out) {
            out.write(frame);
            out.flush();
        }
    }

    /** 次の1件を読む。相手が閉じていれば null。 */
    public static Map<String, Object> read(InputStream in) throws IOException {
        DataInputStream data = new DataInputStream(in);
        int first = data.read();
        if (first < 0) return null;
        int length;
        try {
            length = (first << 24) | (data.readUnsignedByte() << 16) | (data.readUnsignedByte() << 8) | data.readUnsignedByte();
            if (length <= 0 || length > MAX_BYTES) throw new BrokenFrameException("長さが正しくありません: " + length);
            byte[] body = new byte[length];
            data.readFully(body);
            Map<String, Object> message = JSON.readValue(body, MAP);
            if (message == null) throw new BrokenFrameException("中身がありません");
            return message;
        } catch (EOFException e) {
            throw new BrokenFrameException("途中で切れました");
        } catch (JacksonException e) {
            throw new BrokenFrameException("JSONとして読めません");
        }
    }
}
