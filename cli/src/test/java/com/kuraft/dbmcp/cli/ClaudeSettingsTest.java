package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class ClaudeSettingsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String OTHERS = """
            {"model":"x","permissions":{"allow":["Bash(ls)"],"deny":["Read(.env)"],"defaultMode":"plan"},
             "hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"check"}]}],
                      "Stop":[{"hooks":[{"type":"command","command":"bell"}]}]}}""";

    private static ClaudeSettings open(ObjectNode root) { return new ClaudeSettings(root, "~/.db-mcp"); }

    private static String added(String text) throws Exception {
        ObjectNode root = JsonFile.parse(text);
        open(root).add();
        return JsonFile.text(root);
    }

    @Test void addsRulesAndHooksToNothing() throws Exception {
        for (String empty : new String[] {"", "{}"}) {
            JsonNode n = JSON.readTree(added(empty));
            assertEquals("mcp__db-mcp__*", n.at("/permissions/allow/0").stringValue());
            assertEquals("mcp__db-mcp__sync_session", n.at("/permissions/deny/0").stringValue());
            assertEquals("Read(~/.db-mcp/**)", n.at("/permissions/deny/1").stringValue());
            assertEquals("${tool_use_id}", n.at("/hooks/PreToolUse/0/hooks/0/input/toolUseId").stringValue());
            assertEquals("clear|resume", n.at("/hooks/SessionEnd/0/matcher").stringValue());
        }
    }

    @Test void keepsOtherSettingsAndRemoveRestoresThem() throws Exception {
        String after = added(OTHERS);
        JsonNode n = JSON.readTree(after);
        assertEquals("Bash(ls)", n.at("/permissions/allow/0").stringValue());
        assertEquals("check", n.at("/hooks/PreToolUse/0/hooks/0/command").stringValue());
        assertEquals(2, n.at("/hooks/PreToolUse").size());
        ObjectNode back = JsonFile.parse(after);
        open(back).remove();
        assertEquals(JSON.readTree(OTHERS), back);
    }

    @Test void secondAddChangesNothing() throws Exception {
        String once = added(OTHERS);
        ObjectNode root = JsonFile.parse(once);
        ClaudeSettings s = open(root);
        s.add();
        assertEquals(List.of(), s.changes);
        assertEquals(once, JsonFile.text(root));
    }

    @Test void replacesOldFormOfOurHookButKeepsNeighbours() throws Exception {
        JsonNode n = JSON.readTree(added("""
                {"hooks":{"SessionEnd":[{"matcher":"clear","hooks":[
                  {"type":"mcp_tool","server":"db-mcp","tool":"sync_session","input":{}},
                  {"type":"command","command":"mine"}]}]}}"""));
        assertEquals(1, n.at("/hooks/SessionEnd/0/hooks").size());
        assertEquals("mine", n.at("/hooks/SessionEnd/0/hooks/0/command").stringValue());
        assertEquals("clear|resume", n.at("/hooks/SessionEnd/1/matcher").stringValue());
    }

    @Test void removeFromCleanFileChangesNothing() throws Exception {
        ClaudeSettings s = open(JsonFile.parse(OTHERS));
        s.remove();
        assertEquals(List.of(), s.changes);
    }

    @Test void refusesShapesItDoesNotKnow() {
        for (String bad : new String[] {"{\"a\":", "[]", "{\"permissions\":[]}", "{\"permissions\":{\"deny\":\"x\"}}", "{\"hooks\":{\"PreToolUse\":{}}}", "{ // comment\n}"})
            assertThrows(JsonFile.UnusableException.class, () -> added(bad), bad);
    }
}
