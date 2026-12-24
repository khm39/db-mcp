package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ClientCapabilities;
import io.modelcontextprotocol.spec.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.spec.McpSchema.ElicitResult;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import reactor.core.publisher.Mono;

/** A running db-mcp serve and a client from the official SDK. Calls tools and answers the confirmation forms in place of Claude Code. */
final class McpServer implements AutoCloseable {
    /** How to answer the confirmation form. */
    enum Reply {
        ONCE, SESSION, DENY,
        /** Refuses the confirmation itself instead of answering the form. Some apps reply like this without showing the form. */
        DECLINE,
        /** Closes the form. */
        CLOSE,
        /** Keeps it waiting without an answer. */
        IGNORE
    }

    /** The ID on the AI's call, and the ID of the conversation that the hook reports. If session is null, the hook reports nothing. */
    record Turn(String toolUse, String session) {}

    /** Remembers the IDs of the requests sent, so that an interruption can be reported. */
    private static final class Transport extends StdioClientTransport {
        final Queue<JSONRPCRequest> sent = new ConcurrentLinkedQueue<>();

        Transport(ServerParameters parameters) { super(parameters, McpJsonDefaults.getMapper()); }

        @Override public Mono<Void> sendMessage(JSONRPCMessage message) {
            if (message instanceof JSONRPCRequest r) sent.add(r);
            return super.sendMessage(message);
        }
    }

    final McpSyncClient client;
    /** The confirmation forms that appeared, oldest first. */
    final List<ElicitFormRequest> forms = new CopyOnWriteArrayList<>();
    volatile Reply reply = Reply.CLOSE;
    private final CountDownLatch closing = new CountDownLatch(1);
    private final Transport transport;

    McpServer(UserHome home) { this(home, true); }

    /** If forms is false, acts as an app that does not support confirmation forms. */
    McpServer(UserHome home, boolean forms) {
        // Checks that Japanese text survives even if the environment variables do not allow for it
        Map<String, String> environment = new LinkedHashMap<>(home.environment());
        environment.put("LANG", "C");
        transport = new Transport(ServerParameters.builder(home.script().toString()).args("serve").env(environment).build());
        // Kept in the test report, so that the reason for a failure can be seen
        transport.setStdErrorHandler(line -> System.err.println("db-mcp serve: " + line));
        var builder = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(60)).initializationTimeout(Duration.ofSeconds(60));
        if (forms) builder.capabilities(ClientCapabilities.builder().elicitation().build()).elicitation(this::answer);
        client = builder.build();
        client.initialize();
    }

    private ElicitResult answer(ElicitFormRequest form) {
        Reply r = reply;
        forms.add(form);
        if (r == Reply.IGNORE) {
            try {
                closing.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (r == Reply.DECLINE) return new ElicitResult(ElicitResult.Action.DECLINE, null);
        if (r == Reply.IGNORE || r == Reply.CLOSE) return new ElicitResult(ElicitResult.Action.CANCEL, null);
        return new ElicitResult(ElicitResult.Action.ACCEPT, Map.of("decision", r.name().toLowerCase(Locale.ROOT)));
    }

    /** The answers that the form offers. */
    static List<?> choices(ElicitFormRequest form) {
        Map<?, ?> decision = (Map<?, ?>) ((Map<?, ?>) form.requestedSchema().get("properties")).get("decision");
        return ((List<?>) decision.get("oneOf")).stream().<Object>map(c -> ((Map<?, ?>) c).get("const")).toList();
    }

    static Map<String, Object> arguments(Object... keysAndValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) m.put((String) keysAndValues[i], keysAndValues[i + 1]);
        return m;
    }

    private CallToolRequest request(String tool, Map<String, Object> arguments, Turn turn) {
        CallToolRequest.Builder b = CallToolRequest.builder().name(tool).arguments(arguments);
        return turn == null ? b.build() : b.meta(Map.of("claudecode/toolUseId", turn.toolUse)).build();
    }

    private CallToolResult call(String tool, Map<String, Object> arguments, Turn turn) {
        if (turn != null && turn.session != null) hook("call", turn.session, turn.toolUse);
        return client.callTool(request(tool, arguments, turn));
    }

    /** What the hooks of Claude Code send. */
    void hook(String event, String session, String toolUse) {
        Map<String, Object> a = arguments("event", event, "claudeSessionId", session);
        if (toolUse != null) a.put("toolUseId", toolUse);
        assertEquals("{}", text(client.callTool(request("sync_session", a, null))));
    }

    private static String text(CallToolResult r) { return ((TextContent) r.content().getFirst()).text(); }

    Map<String, Object> ok(String tool, Map<String, Object> arguments, Turn turn) {
        CallToolResult r = call(tool, arguments, turn);
        assertNotEquals(Boolean.TRUE, r.isError(), () -> tool + " " + arguments + ": " + text(r));
        return UserHome.json(text(r));
    }

    Map<String, Object> ok(String tool, Map<String, Object> arguments) { return ok(tool, arguments, null); }

    /** Checks that the call fails with this code, and returns the text. */
    String fails(String code, String tool, Map<String, Object> arguments, Turn turn) {
        CallToolResult r = call(tool, arguments, turn);
        assertTrue(Boolean.TRUE.equals(r.isError()) && text(r).startsWith(code), () -> "expected " + code + ". " + tool + " " + arguments + ": " + text(r));
        return text(r);
    }

    String fails(String code, String tool, Map<String, Object> arguments) { return fails(code, tool, arguments, null); }

    Map<String, Object> query(String connection, String sql) { return ok("execute_sql_query", arguments("connectionId", connection, "queryText", sql)); }

    static List<?> rows(Map<String, Object> result) { return (List<?>) result.get("rows"); }

    /** A call that is not waited for. */
    final class Running {
        private final Object id;
        private final CompletableFuture<CallToolResult> result;

        private Running(Object id, CompletableFuture<CallToolResult> result) {
            this.id = id;
            this.result = result;
        }

        /** Reports that the user pressed Esc. */
        void cancel() {
            transport.sendMessage(new JSONRPCNotification("notifications/cancelled", Map.of("requestId", id, "reason", "Esc"))).block();
        }

        boolean answered() { return result.isDone(); }

        String text() { return McpServer.text(result.join()); }
    }

    Running start(String tool, Map<String, Object> arguments) throws Exception {
        transport.sent.clear();
        CompletableFuture<CallToolResult> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(client.callTool(request(tool, arguments, null)));
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        Await.until("the request is sent", () -> !transport.sent.isEmpty());
        return new Running(transport.sent.element().id(), result);
    }

    /** The SQL running on the connection. */
    List<Map<?, ?>> runningQueries(String connection) {
        List<?> all = (List<?>) ok("list_recent_sql_queries", arguments("connectionId", connection)).get("queries");
        return all.stream().<Map<?, ?>>map(q -> (Map<?, ?>) q).filter(q -> "running".equals(q.get("status"))).toList();
    }

    @Override public void close() {
        closing.countDown();
        client.closeGracefully();
    }
}
