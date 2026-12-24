package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

class SandboxTest {
    static JsonNode sandbox(String content) { return JsonMapper.shared().readTree("{\"sandbox\":" + content + "}"); }

    static final String GOOD = "{\"enabled\":true,\"allowUnsandboxedCommands\":false,\"failIfUnavailable\":true}";

    @Test void tellsWhatIsMissing() {
        JsonNode none = MissingNode.getInstance();
        assertEquals(List.of("\"enabled\": true", "\"allowUnsandboxedCommands\": false", "\"failIfUnavailable\": true"), Sandbox.missing(List.of(none, none)));
        assertEquals(List.of("\"allowUnsandboxedCommands\": false", "\"failIfUnavailable\": true"), Sandbox.missing(List.of(none, sandbox("{\"enabled\":true,\"allowUnsandboxedCommands\":\"x\"}"))));
        assertEquals(List.of(), Sandbox.missing(List.of(none, sandbox(GOOD))));
        assertEquals(List.of("\"enabled\": true"), Sandbox.missing(List.of(sandbox("{\"enabled\":false}"), sandbox(GOOD))), "the organization's settings take priority");
        assertEquals(1, Sandbox.advice(List.of(sandbox(GOOD)), "x").size());
    }
}
