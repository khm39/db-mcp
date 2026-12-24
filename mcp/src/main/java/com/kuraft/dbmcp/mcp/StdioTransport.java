package com.kuraft.dbmcp.mcp;

import com.kuraft.dbmcp.core.Cancellation;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransport;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Mono;

/**
 * Communicates over standard input and output. Each line is one message.
 *
 * <p>StdioServerTransportProvider in the official SDK 2.2.1 discards the notification of an interruption (notifications/cancelled). A change would
 * then be committed even if the user pressed Esc, so this class is used instead. It passes the notification to the Cancellation of the request with the same ID.
 * SDK 3.0 handles interruptions itself, so this class can be removed when moving to it.
 */
final class StdioTransport implements McpServerTransportProvider, McpServerTransport {
    private static final String CANCELLED = "notifications/cancelled";
    private static final String CONTEXT_KEY = "db-mcp.cancellation";

    private final McpJsonMapper json;
    private final BufferedReader in;
    private final OutputStream out;
    /** The requests that have not been answered yet. */
    private final Map<Object, Cancellation> active = new ConcurrentHashMap<>();
    private McpServerSession session;

    StdioTransport(McpJsonMapper json, InputStream in, OutputStream out) {
        this.json = json;
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
    }

    /** From a tool call, finds the signal for interrupting its request. */
    static Cancellation cancellation(McpTransportContext context) {
        return context.get(CONTEXT_KEY) instanceof Cancellation c ? c : new Cancellation();
    }

    /** Keeps reading until the app closes standard input. */
    void serve() {
        try {
            for (String line; (line = in.readLine()) != null; ) if (!line.isBlank()) receive(line);
        } catch (IOException e) {
            System.err.println("db-mcp: standard input can no longer be read: " + e.getMessage());
        }
    }

    private void receive(String line) {
        JSONRPCMessage message;
        try {
            message = McpSchema.deserializeJsonRpcMessage(json, line);
        } catch (IOException | RuntimeException e) {
            System.err.println("db-mcp: skipped a message that could not be read: " + e.getClass().getSimpleName());
            return;
        }
        if (message instanceof JSONRPCNotification n && CANCELLED.equals(n.method())) {
            cancel(n);
            return;
        }
        Cancellation cancellation = new Cancellation();
        if (message instanceof JSONRPCRequest r) active.put(r.id(), cancellation);
        session.handle(message)
                .contextWrite(c -> c.put(McpTransportContext.KEY, McpTransportContext.create(Map.of(CONTEXT_KEY, cancellation))))
                .subscribe(done -> {}, e -> System.err.println("db-mcp: could not handle a message: " + e));
    }

    private void cancel(JSONRPCNotification n) {
        Object id = n.params() instanceof Map<?, ?> p ? p.get("requestId") : null;
        Cancellation c = id == null ? null : active.remove(id);
        // Stopping can take a few seconds. Keep reading the next messages meanwhile.
        if (c != null) Thread.ofVirtual().start(c::cancel);
    }

    @Override public Mono<Void> sendMessage(JSONRPCMessage message) { return Mono.fromRunnable(() -> send(message)); }

    private void send(JSONRPCMessage message) {
        // By the protocol, an interrupted request gets no reply.
        Object answered = message instanceof JSONRPCResponse r ? r.id() : null;
        if (answered != null && !active.containsKey(answered)) return;
        try {
            byte[] line = (json.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (out) {
                out.write(line);
                out.flush();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            // If busy became false before the writing is done, a reply near the end would be cut off.
            if (answered != null) active.remove(answered);
        }
    }

    /** Whether there are requests that have not been answered. */
    boolean busy() { return !active.isEmpty(); }

    @Override public void setSessionFactory(McpServerSession.Factory factory) { session = factory.create(this); }

    @Override public Mono<Void> notifyClients(String method, Object params) { return session.sendNotification(method, params); }

    @Override public <T> T unmarshalFrom(Object data, TypeRef<T> type) { return json.convertValue(data, type); }

    @Override public List<String> protocolVersions() { return McpServerTransportProvider.super.protocolVersions(); }

    @Override public Mono<Void> closeGracefully() { return Mono.empty(); }

    @Override public void close() {}
}
