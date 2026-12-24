package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ClaudeSettingsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String OTHERS = """
            {"model":"x","permissions":{"allow":["Bash(ls)"],"deny":["Read(.env)"],"defaultMode":"plan"},
             "hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"check"}]}],
                      "Stop":[{"hooks":[{"type":"command","command":"bell"}]}]}}""";

    private static ClaudeSettings open(String text) throws Exception { return new ClaudeSettings(text, "~/.db-mcp"); }

    private static String added(String text) throws Exception {
        ClaudeSettings s = open(text);
        s.add();
        return s.text();
    }

    @Test void addsRulesAndHooksToNothing() throws Exception {
        for (String empty : new String[] {null, "", "{}"}) {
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
        ClaudeSettings back = open(after);
        back.remove();
        assertEquals(JSON.readTree(OTHERS), JSON.readTree(back.text()));
    }

    @Test void secondAddChangesNothing() throws Exception {
        String once = added(OTHERS);
        ClaudeSettings s = open(once);
        s.add();
        assertEquals(List.of(), s.changes);
        assertEquals(once, s.text());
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
        ClaudeSettings s = open(OTHERS);
        s.remove();
        assertEquals(List.of(), s.changes);
    }

    @Test void refusesShapesItDoesNotKnow() {
        for (String bad : new String[] {"{\"a\":", "[]", "{\"permissions\":[]}", "{\"permissions\":{\"deny\":\"x\"}}", "{\"hooks\":{\"PreToolUse\":{}}}", "{ // コメント\n}"})
            assertThrows(ClaudeSettings.UnusableException.class, () -> added(bad), bad);
    }
}
