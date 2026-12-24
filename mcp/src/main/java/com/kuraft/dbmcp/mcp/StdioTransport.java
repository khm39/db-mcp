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
 * 標準入出力でのやりとり。1行が1つのメッセージ。
 *
 * <p>公式SDK 2.2.1の StdioServerTransportProvider は、中断の知らせ（notifications/cancelled）を捨てる。利用者がEscを押しても
 * 変更が確定してしまうので、代わりに使う。知らせは、同じ番号の依頼の Cancellation に伝える。
 * SDK 3.0は自分で中断を扱うので、移るときにこのクラスは消せる。
 */
final class StdioTransport implements McpServerTransportProvider, McpServerTransport {
    private static final String CANCELLED = "notifications/cancelled";
    private static final String CONTEXT_KEY = "db-mcp.cancellation";

    private final McpJsonMapper json;
    private final BufferedReader in;
    private final OutputStream out;
    /** 答えをまだ返していない依頼。 */
    private final Map<Object, Cancellation> active = new ConcurrentHashMap<>();
    private McpServerSession session;

    StdioTransport(McpJsonMapper json, InputStream in, OutputStream out) {
        this.json = json;
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
    }

    /** ツールの呼び出しから、その依頼の中断の合図を引く。 */
    static Cancellation cancellation(McpTransportContext context) {
        return context.get(CONTEXT_KEY) instanceof Cancellation c ? c : new Cancellation();
    }

    /** 相手が標準入力を閉じるまで、読み続ける。 */
    void serve() {
        try {
            for (String line; (line = in.readLine()) != null; ) if (!line.isBlank()) receive(line);
        } catch (IOException e) {
            System.err.println("db-mcp: 標準入力を読めなくなりました: " + e.getMessage());
        }
    }

    private void receive(String line) {
        JSONRPCMessage message;
        try {
            message = McpSchema.deserializeJsonRpcMessage(json, line);
        } catch (IOException | RuntimeException e) {
            System.err.println("db-mcp: 読めないメッセージを飛ばしました: " + e.getClass().getSimpleName());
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
                .subscribe(done -> {}, e -> System.err.println("db-mcp: メッセージを処理できませんでした: " + e));
    }

    private void cancel(JSONRPCNotification n) {
        Object id = n.params() instanceof Map<?, ?> p ? p.get("requestId") : null;
        Cancellation c = id == null ? null : active.remove(id);
        // 止まるまで数秒かかることがある。その間も、次のメッセージを読む。
        if (c != null) Thread.ofVirtual().start(c::cancel);
    }

    @Override public Mono<Void> sendMessage(JSONRPCMessage message) { return Mono.fromRunnable(() -> send(message)); }

    private void send(JSONRPCMessage message) {
        // 中断した依頼には、答えを返さない決まり。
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
            // 書き終わる前に busy が false になると、終わりぎわの答えが途中で切れる。
            if (answered != null) active.remove(answered);
        }
    }

    /** 答えを返していない依頼があるか。 */
    boolean busy() { return !active.isEmpty(); }

    @Override public void setSessionFactory(McpServerSession.Factory factory) { session = factory.create(this); }

    @Override public Mono<Void> notifyClients(String method, Object params) { return session.sendNotification(method, params); }

    @Override public <T> T unmarshalFrom(Object data, TypeRef<T> type) { return json.convertValue(data, type); }

    @Override public List<String> protocolVersions() { return McpServerTransportProvider.super.protocolVersions(); }

    @Override public Mono<Void> closeGracefully() { return Mono.empty(); }

    @Override public void close() {}
}
