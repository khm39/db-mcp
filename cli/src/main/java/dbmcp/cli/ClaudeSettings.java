package dbmcp.cli;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Claude Codeの settings.json に、dbmcpのルールとフックを足したり外したりする。ほかの設定は変えない。 */
final class ClaudeSettings {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final String ALLOW = "mcp__dbmcp__*";

    private final ObjectNode root;
    private final List<String> deny;
    final List<String> changes = new ArrayList<>();

    /** 直し方が分からない形なので、触らない。 */
    static final class UnusableException extends Exception {
        UnusableException(String message) { super(message, null, false, false); }
    }

    /** homeRule は、権限のルールで ~/.dbmcp を表す書き方。 */
    ClaudeSettings(String text, String homeRule) throws UnusableException {
        this.deny = List.of("mcp__dbmcp__sync_session", "Read(" + homeRule + "/**)", "Edit(" + homeRule + "/**)", "Bash(dbmcp *)");
        try {
            JsonNode n = text == null || text.isBlank() ? JSON.createObjectNode() : JSON.readTree(text);
            if (!(n instanceof ObjectNode o)) throw new UnusableException("中身が { } の形ではありません");
            root = o;
        } catch (JacksonException e) {
            throw new UnusableException("正しいJSONではありません（" + e.getLocation().getLineNr() + "行目）");
        }
    }

    void add() throws UnusableException {
        ObjectNode permissions = object(root, "permissions");
        addText(array(permissions, "allow", "permissions."), ALLOW, "permissions.allow");
        ArrayNode d = array(permissions, "deny", "permissions.");
        for (String rule : deny) addText(d, rule, "permissions.deny");
        ObjectNode hooks = object(root, "hooks");
        addHook(hooks, "PreToolUse", "mcp__dbmcp__.*", "call");
        addHook(hooks, "SessionEnd", "clear|resume", "end");
    }

    void remove() throws UnusableException {
        if (root.get("permissions") instanceof ObjectNode permissions) {
            removeText(permissions, "allow", List.of(ALLOW));
            removeText(permissions, "deny", deny);
            if (permissions.isEmpty()) root.remove("permissions");
        }
        if (root.get("hooks") instanceof ObjectNode hooks) {
            for (String event : List.of("PreToolUse", "SessionEnd")) removeHook(hooks, event);
            if (hooks.isEmpty()) root.remove("hooks");
        }
    }

    boolean hooksDisabled() { return root.path("disableAllHooks").asBoolean(false); }

    String text() {
        DefaultIndenter indent = new DefaultIndenter("  ", "\n");
        return JSON.writer().with(new DefaultPrettyPrinter().withObjectIndenter(indent).withArrayIndenter(indent)
                .withSeparators(tools.jackson.core.util.Separators.createDefaultInstance()
                        .withObjectNameValueSpacing(tools.jackson.core.util.Separators.Spacing.AFTER))).writeValueAsString(root) + "\n";
    }

    private static ObjectNode object(ObjectNode parent, String key) throws UnusableException {
        JsonNode n = parent.get(key);
        if (n == null) return parent.putObject(key);
        if (n instanceof ObjectNode o) return o;
        throw new UnusableException(key + " の形が、知っているものと違います");
    }

    private static ArrayNode array(ObjectNode parent, String key, String path) throws UnusableException {
        JsonNode n = parent.get(key);
        if (n == null) return parent.putArray(key);
        if (n instanceof ArrayNode a) return a;
        throw new UnusableException(path + key + " の形が、知っているものと違います");
    }

    private void addText(ArrayNode a, String text, String where) {
        for (JsonNode n : a) if (n.isString() && n.stringValue().equals(text)) return;
        a.add(text);
        changes.add("+ " + where + ": " + text);
    }

    private void removeText(ObjectNode parent, String key, List<String> texts) {
        if (!(parent.get(key) instanceof ArrayNode a)) return;
        for (int i = a.size() - 1; i >= 0; i--)
            if (a.get(i).isString() && texts.contains(a.get(i).stringValue())) changes.add("- permissions." + key + ": " + a.remove(i).stringValue());
        if (a.isEmpty()) parent.remove(key);
    }

    private static ObjectNode hook(String matcher, String event) {
        ObjectNode input = JSON.createObjectNode().put("event", event).put("claudeSessionId", "${session_id}");
        if (event.equals("call")) input.put("toolUseId", "${tool_use_id}");
        ObjectNode h = JSON.createObjectNode().put("type", "mcp_tool").put("server", "dbmcp").put("tool", "sync_session");
        h.set("input", input);
        ObjectNode group = JSON.createObjectNode().put("matcher", matcher);
        group.putArray("hooks").add(h);
        return group;
    }

    private static boolean ours(JsonNode h) {
        return "dbmcp".equals(h.path("server").asString("")) && "sync_session".equals(h.path("tool").asString(""));
    }

    private void addHook(ObjectNode hooks, String event, String matcher, String input) throws UnusableException {
        ArrayNode groups = array(hooks, event, "hooks.");
        ObjectNode wanted = hook(matcher, input);
        for (JsonNode g : groups) if (g.equals(wanted)) return;
        removeHook(hooks, event); // 前の版が足した、古い形
        array(hooks, event, "hooks.").add(wanted);
        changes.add("+ hooks." + event + ": " + matcher + " のときに dbmcp の sync_session へ会話の番号を知らせる");
    }

    private void removeHook(ObjectNode hooks, String event) {
        if (!(hooks.get(event) instanceof ArrayNode groups)) return;
        for (int i = groups.size() - 1; i >= 0; i--) {
            if (!(groups.get(i).get("hooks") instanceof ArrayNode list)) continue;
            boolean removed = false;
            for (int k = list.size() - 1; k >= 0; k--)
                if (ours(list.get(k))) {
                    list.remove(k);
                    removed = true;
                }
            if (!removed) continue;
            changes.add("- hooks." + event + ": sync_session への知らせ");
            if (list.isEmpty()) groups.remove(i);
        }
        if (groups.isEmpty()) hooks.remove(event);
    }
}
