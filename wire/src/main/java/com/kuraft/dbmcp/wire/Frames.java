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

/** The messages between DB MCP and a driver process. The first 4 bytes are the length, followed by JSON in UTF-8. */
public final class Frames {
    public static final int PROTOCOL = 1;
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    public static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private Frames() {}

    /** The message is malformed. The other process can no longer be trusted, so it is stopped. */
    public static final class BrokenFrameException extends IOException {
        public BrokenFrameException(String message) { super(message); }
    }

    public static void write(OutputStream out, Map<String, ?> message) throws IOException {
        byte[] body = JSON.writeValueAsBytes(message);
        if (body.length > MAX_BYTES) throw new BrokenFrameException("The message is too large: " + body.length + " bytes");
        byte[] frame = ByteBuffer.allocate(4 + body.length).putInt(body.length).put(body).array();
        synchronized (out) {
            out.write(frame);
            out.flush();
        }
    }

    /** Reads the next message. Null if the other side has closed the stream. */
    public static Map<String, Object> read(InputStream in) throws IOException {
        DataInputStream data = new DataInputStream(in);
        int first = data.read();
        if (first < 0) return null;
        int length;
        try {
            length = (first << 24) | (data.readUnsignedByte() << 16) | (data.readUnsignedByte() << 8) | data.readUnsignedByte();
            if (length <= 0 || length > MAX_BYTES) throw new BrokenFrameException("Invalid length: " + length);
            byte[] body = new byte[length];
            data.readFully(body);
            Map<String, Object> message = JSON.readValue(body, MAP);
            if (message == null) throw new BrokenFrameException("The message is empty");
            return message;
        } catch (EOFException e) {
            throw new BrokenFrameException("The message was cut off");
        } catch (JacksonException e) {
            throw new BrokenFrameException("The message is not valid JSON");
        }
    }
}
