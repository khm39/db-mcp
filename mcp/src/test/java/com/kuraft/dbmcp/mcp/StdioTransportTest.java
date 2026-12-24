package com.kuraft.dbmcp.mcp;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.Cancellation;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class StdioTransportTest {
    private final BlockingQueue<Cancellation> called = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> replies = new LinkedBlockingQueue<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private PipedOutputStream client;
    private StdioTransport transport;
    private Thread serving;

    @BeforeEach void start() throws IOException {
        client = new PipedOutputStream();
        PipedOutputStream out = new PipedOutputStream();
        BufferedReader reader = new BufferedReader(new InputStreamReader(new PipedInputStream(out, 1 << 16), StandardCharsets.UTF_8));
        Thread.ofVirtual().start(() -> {
            try {
                for (String line; (line = reader.readLine()) != null; ) replies.add(line);
            } catch (IOException e) {
                // It has ended.
            }
        });
        transport = new StdioTransport(McpJsonDefaults.getMapper(), new PipedInputStream(client, 1 << 16), out);
        McpServer.sync(transport).serverInfo("test", "1").capabilities(ServerCapabilities.builder().tools(false).build())
                .tools(new SyncToolSpecification(Tool.builder("wait", Map.of("type", "object")).build(), (x, q) -> {
                    called.add(StdioTransport.cancellation(x.transportContext()));
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return CallToolResult.builder().addTextContent("done").build();
                })).build();
        serving = Thread.ofPlatform().daemon().start(transport::serve);
        send("{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");
        send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    }

    @AfterEach void stop() throws IOException {
        release.countDown();
        client.close();
    }

    private void send(String line) throws IOException {
        client.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        client.flush();
    }

    private void call(String id) throws IOException { send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\"wait\",\"arguments\":{}}}"); }

    private void cancel(String id) throws IOException { send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":" + id + "}}"); }

    private String reply(String id) throws InterruptedException {
        while (true) {
            String r = replies.poll(5, TimeUnit.SECONDS);
            assertNotNull(r, "no reply: " + id);
            if (r.contains("\"id\":" + id)) return r;
        }
    }

    @Test void cancelsOnlyTheRequestedCall() throws Exception {
        reply("0");
        call("1");
        Cancellation first = called.take();
        call("\"二\"");
        Cancellation second = called.take();
        CountDownLatch told = new CountDownLatch(1);
        first.onCancel(told::countDown);
        cancel("99");
        send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\"}");
        cancel("1");
        assertTrue(told.await(5, TimeUnit.SECONDS));
        assertFalse(second.requested());
        assertTrue(transport.busy());
        release.countDown();
        assertTrue(reply("\"二\"").contains("done"));
        send("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
        String next = replies.poll(5, TimeUnit.SECONDS);
        assertTrue(next.contains("\"id\":3"), "an interrupted request gets no reply: " + next);
    }

    @Test void skipsBrokenLinesAndFinishesTheLastReply() throws Exception {
        reply("0");
        send("");
        send("{ not JSON");
        send("[]");
        call("1");
        called.take();
        client.close();
        serving.join(5000);
        assertFalse(serving.isAlive(), "ends when standard input is closed");
        assertTrue(transport.busy(), "there is no reply yet");
        release.countDown();
        assertTrue(reply("1").contains("done"));
        for (int i = 0; i < 100 && transport.busy(); i++) Thread.sleep(10);
        assertFalse(transport.busy());
    }
}
