package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.wire.Frames;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;

/** 偽のAnthropic API。利用者が決まった言葉を打つとツールを呼び、結果が返るとそのまま復唱する。 */
final class FakeAnthropicApi implements AutoCloseable {
    /** AIに呼ばせるツール。 */
    record Call(String tool, Map<String, Object> arguments) {}

    /** 復唱したツールの結果の数。 */
    final AtomicInteger results = new AtomicInteger();
    private final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    private final Map<String, Call> calls;
    private final Path log;

    /** calls は、利用者の言葉と、それで呼ぶツール。受け取った依頼は log に残す。 */
    FakeAnthropicApi(Map<String, Call> calls, Path log) throws IOException {
        this.calls = calls;
        this.log = log;
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            byte[] body = x.getRequestBody().readAllBytes();
            if (!x.getRequestMethod().equals("POST") || !x.getRequestURI().getPath().endsWith("/messages")) {
                reply(x, "application/json", "{\"input_tokens\": 10}");
                return;
            }
            JsonNode request = Frames.JSON.readTree(body);
            record(request);
            Map<String, Object> block = answer(request);
            String stop = block.get("type").equals("tool_use") ? "tool_use" : "end_turn";
            if (request.path("stream").asBoolean(false)) reply(x, "text/event-stream", stream(request, block, stop));
            else reply(x, "application/json", message(request, List.of(block), stop));
        }
    }

    private static void reply(HttpExchange x, String type, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("content-type", type);
        boolean head = x.getRequestMethod().equals("HEAD");
        x.sendResponseHeaders(200, head ? -1 : body.length);
        if (!head) x.getResponseBody().write(body);
    }

    private synchronized void record(JsonNode request) throws IOException {
        List<String> tools = request.path("tools").valueStream().map(t -> t.path("name").asString("")).filter(n -> n.contains("db-mcp")).toList();
        JsonNode messages = request.path("messages");
        Files.writeString(log, json(Map.of("db-mcp", tools, "last", messages.path(messages.size() - 1))) + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** 返す中身。1つだけ。 */
    private Map<String, Object> answer(JsonNode request) {
        // Claude Codeは利用者の文の後ろに別の文を足すことがあるので、最後の言葉がツールの結果より後かどうかで決める
        Call asked = null;
        JsonNode result = null;
        for (JsonNode block : blocks(request)) {
            if (block.path("type").asString("").equals("tool_result")) {
                result = block.path("content");
                asked = null;
            } else {
                asked = calls.getOrDefault(block.path("text").asString("").strip(), asked);
            }
        }
        if (asked != null) {
            String tool = asked.tool;
            String name = request.path("tools").valueStream().map(t -> t.path("name").asString("")).filter(n -> n.endsWith(tool)).findFirst().orElse(null);
            if (name != null) return Map.of("type", "tool_use", "id", id("toolu_"), "name", name, "input", asked.arguments);
        }
        if (result == null) return Map.of("type", "text", "text", "no tool");
        results.incrementAndGet();
        String text = json(result);
        return Map.of("type", "text", "text", "RESULT: " + text.substring(0, Math.min(text.length(), 300)));
    }

    /** 会話の中身を、古い順に1列に並べる。 */
    private static List<JsonNode> blocks(JsonNode request) {
        List<JsonNode> all = new ArrayList<>();
        for (JsonNode m : request.path("messages")) {
            JsonNode content = m.path("content");
            if (content.isArray()) content.forEach(all::add);
            else all.add(Frames.JSON.valueToTree(Map.of("type", "text", "text", content.asString(""))));
        }
        return all;
    }

    /** 同じ番号を返すと、Claude Codeが前の答えと同じものとして扱うので、毎回変える。 */
    private static String id(String prefix) { return prefix + UUID.randomUUID().toString().replace("-", ""); }

    private static String message(JsonNode request, List<?> content, String stop) {
        return """
            {"id": "%s", "type": "message", "role": "assistant", "model": %s, "content": %s, "stop_reason": %s, "stop_sequence": null, \
            "usage": {"input_tokens": 1, "output_tokens": 1}}""".formatted(id("msg_"), json(request.path("model")), json(content), json(stop));
    }

    /** 中身を、少しずつ送る形に直す。 */
    private static String stream(JsonNode request, Map<String, Object> block, String stop) {
        Map<String, Object> empty = new LinkedHashMap<>(block), delta;
        if (stop.equals("tool_use")) {
            empty.put("input", Map.of());
            delta = Map.of("type", "input_json_delta", "partial_json", json(block.get("input")));
        } else {
            empty.put("text", "");
            delta = Map.of("type", "text_delta", "text", block.get("text"));
        }
        return event("message_start", ", \"message\": " + message(request, List.of(), null))
                + event("content_block_start", ", \"index\": 0, \"content_block\": " + json(empty))
                + event("content_block_delta", ", \"index\": 0, \"delta\": " + json(delta))
                + event("content_block_stop", ", \"index\": 0")
                + event("message_delta", ", \"delta\": {\"stop_reason\": \"" + stop + "\", \"stop_sequence\": null}, \"usage\": {\"output_tokens\": 1}")
                + event("message_stop", "");
    }

    private static String event(String name, String fields) { return "event: " + name + "\ndata: {\"type\": \"" + name + "\"" + fields + "}\n\n"; }

    private static String json(Object value) { return Frames.JSON.writeValueAsString(value); }

    @Override public void close() { server.stop(0); }
}
