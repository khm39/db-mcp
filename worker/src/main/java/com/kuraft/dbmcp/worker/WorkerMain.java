package com.kuraft.dbmcp.worker;

import com.kuraft.dbmcp.wire.Frames;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The entry point of the driver process. Runs the requests that DB MCP sends on standard input one at a time, and replies on standard output.
 * Ends as soon as standard input is closed.
 */
public final class WorkerMain {
    private WorkerMain() {}

    public static void main(String[] args) {
        InputStream in = new BufferedInputStream(System.in);
        OutputStream out = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out));
        // Redirected before the driver is loaded, so that the messages survive even if the driver writes to standard output.
        System.setOut(System.err);

        Session session = new Session();
        ExecutorService jobs = Executors.newSingleThreadExecutor();
        int exit = 0;
        try {
            for (Map<String, Object> request; (request = Frames.read(in)) != null; ) {
                Map<String, Object> message = request;
                if ("cancel".equals(message.get("type"))) {
                    session.cancel(message.get("target"));
                } else {
                    session.accepted(message.get("id"));
                    jobs.execute(() -> answer(session, message, out));
                }
            }
        } catch (IOException e) {
            System.err.println("db-mcp-worker: " + e.getMessage());
            exit = 1;
        }
        // Does not wait for running SQL or for the driver's threads.
        Runtime.getRuntime().halt(exit);
    }

    private static void answer(Session session, Map<String, Object> request, OutputStream out) {
        Map<String, Object> reply = new LinkedHashMap<>();
        try {
            Map<String, Object> value = session.handle(request);
            reply.put("type", "hello".equals(request.get("type")) ? "ready" : "result");
            reply.put("id", request.get("id"));
            reply.putAll(value);
        } catch (Failure e) {
            reply.put("type", "error");
            reply.put("id", request.get("id"));
            reply.putAll(e.toMessage());
        } catch (OutOfMemoryError e) {
            Runtime.getRuntime().halt(3);
        } catch (Throwable e) {
            // Errors inside the driver, such as LinkageError, also end up here.
            reply.put("type", "error");
            reply.put("id", request.get("id"));
            reply.putAll(new Failure("DRIVER_FAILED", session.hideSecrets(e.toString())).toMessage());
        }
        try {
            Frames.write(out, reply);
        } catch (IOException e) {
            System.err.println("db-mcp-worker: " + e.getMessage());
            Runtime.getRuntime().halt(2);
        }
    }
}
